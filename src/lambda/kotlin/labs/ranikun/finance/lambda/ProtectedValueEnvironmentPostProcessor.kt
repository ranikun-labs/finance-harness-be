package labs.ranikun.finance.lambda

import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.env.MapPropertySource
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

/**
 * Lambda 시작 시 보호 값(비밀)과 DB 연결 TLS 설정을 확정한다(RPL-637).
 *
 * 1) 프로필: `lambda`는 `dev`·`local`·`test`와 함께 활성화되면 시작을 거절한다.
 * 2) DB 연결: `spring.datasource.url`은 `sslmode=verify-full`과 Lambda zip 루트의 RDS CA(`/var/task/rds-ca.pem`)를 쓴다.
 *    주소에 없으면 채우고, 더 약한 `sslmode`·다른 CA 경로·SSL 우회 파라미터가 있으면 거절한다.
 * 3) 비밀: 고정 계약 `APP_PROTECTED_VALUE_REFS` = JSON 객체 `{"<Spring 속성 이름>": "<ARN>" 또는 "<ARN>#<JSON 키>"}`.
 *    - 같은 키가 두 번 나오면 거절한다(마지막 값이 조용히 이기지 않게 한다).
 *    - 같은 비밀(ARN)은 한 번만 조회한다.
 *    - 비밀 읽기 전체가 하나의 제한 시간(5초)을 공유한다. 남은 시간을 호출마다 넘기고, 예산을 넘으면 시작을 멈춘다.
 * 4) 오류 문구에는 속성 이름과 짧은 사유만 남긴다. 값·ARN·URL·응답 본문은 남기지 않는다.
 *
 * `lambda` 프로필에서만 동작한다. ECS 등 다른 실행에는 영향이 없다.
 */
class ProtectedValueEnvironmentPostProcessor(
    private val readerFactory: () -> SecretStringReader = { readerOverride ?: AwsSecretStringReader() },
    private val totalBudget: Duration = TOTAL_READ_BUDGET,
    private val clock: () -> Long = System::nanoTime,
) : EnvironmentPostProcessor {

    private val mapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build()

    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        if (LAMBDA_PROFILE !in environment.activeProfiles) return
        rejectForbiddenProfiles(environment)
        rejectDbConnectionOverrides(environment)

        val dbUrl = normalizedDbUrl(environment)

        val rawRefs = environment.getProperty(REFS_VARIABLE)
            ?: fail(REFS_VARIABLE, "missing")
        val refs = parseRefs(rawRefs)
        for (required in REQUIRED_PROPERTIES) {
            if (required !in refs) fail(required, "not declared in $REFS_VARIABLE")
        }
        for (property in refs.keys) {
            if (isForbiddenDbOverride(property)) fail(property, DB_OVERRIDE_REASON)
        }

        // 같은 비밀은 한 번만 조회한다. 읽은 문자열은 이 호출 안에서만 쓰고 버린다.
        val reader by lazy { readerFactory() }
        val secretStrings = HashMap<String, String>()
        val resolved = LinkedHashMap<String, String>()
        val deadline = clock() + totalBudget.toNanos()
        for ((property, ref) in refs) {
            val secretString = secretStrings.getOrPut(ref.arn) {
                val remaining = deadline - clock()
                if (remaining <= 0) fail("secret reads", "total time limit exceeded")
                val value = try {
                    reader.read(ref.arn, ref.region, Duration.ofNanos(remaining))
                } catch (e: Exception) {
                    fail(property, "read failed: ${e::class.java.simpleName}")
                }
                if (clock() > deadline) fail("secret reads", "total time limit exceeded")
                value ?: fail(property, "secret has no string value")
            }
            resolved[property] = valueOf(property, secretString, ref.key)
        }
        if (resolved.values.any { it.isBlank() }) fail("protected values", "blank value")

        resolved[DB_URL_PROPERTY] = dbUrl
        environment.propertySources.addFirst(MapPropertySource(SOURCE_NAME, resolved.toMap()))
    }

    /** 운영은 항상 zip 루트 CA다. 시험 주입점은 코드에서만 바꾸며, 환경변수·속성으로는 바꿀 수 없다. */
    private fun rdsCaPath(): String = trustedCaPathForTests ?: LAMBDA_RDS_CA_PATH

    /**
     * 모든 속성원(환경변수, 시스템 속성, SPRING_APPLICATION_JSON, yml)을 훑어 DB 연결을 바꾸는 이름을 거절한다.
     * 이름은 느슨한 표기(점·하이픈·밑줄·대소문자)를 모두 같은 키로 본다. 값은 읽지 않는다.
     */
    private fun rejectDbConnectionOverrides(environment: ConfigurableEnvironment) {
        for (source in environment.propertySources) {
            if (source !is EnumerablePropertySource<*>) continue
            for (name in source.propertyNames) {
                if (isForbiddenDbOverride(name)) fail(name, DB_OVERRIDE_REASON)
            }
        }
    }

    private fun rejectForbiddenProfiles(environment: ConfigurableEnvironment) {
        val combined = environment.activeProfiles.filter { it in FORBIDDEN_PROFILES }
        if (combined.isNotEmpty()) fail("active profiles", "lambda cannot be combined with dev, local or test")
    }

    /**
     * DB URL의 TLS 설정을 확정한다. 약한 값은 고치지 않고 거절한다. 값이 없는 항목만 채운다.
     * 우회 가능 파라미터(ssl, sslfactory, sslfactoryarg, sslhostnameverifier)와 같은 항목의 중복은 모두 거절한다.
     */
    private fun normalizedDbUrl(environment: ConfigurableEnvironment): String {
        val raw = try {
            environment.getProperty(DB_URL_PROPERTY)
        } catch (_: IllegalArgumentException) {
            null
        } ?: fail(DB_URL_PROPERTY, "missing or unresolved")
        if (!raw.startsWith(JDBC_PREFIX)) fail(DB_URL_PROPERTY, "must be a jdbc:postgresql URL")

        val base = raw.substringBefore('?')
        val params = raw.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
        val names = params.map { it.substringBefore('=').lowercase() }

        if (names.any { it in SSL_BYPASS_PARAMS }) fail(DB_URL_PROPERTY, "SSL override parameter is not allowed")
        if (SSL_PARAMS.any { name -> names.count { it == name } > 1 }) {
            fail(DB_URL_PROPERTY, "duplicate SSL parameter")
        }
        val sslmode = params.firstOrNull { it.substringBefore('=').lowercase() == "sslmode" }?.substringAfter('=', "")
        if (sslmode != null && sslmode != SSL_MODE) fail(DB_URL_PROPERTY, "sslmode must be $SSL_MODE")
        val rootCert = params.firstOrNull { it.substringBefore('=').lowercase() == "sslrootcert" }?.substringAfter('=', "")
        val caPath = rdsCaPath()
        if (rootCert != null && rootCert != caPath) {
            fail(DB_URL_PROPERTY, "sslrootcert must be the bundled RDS CA")
        }

        val kept = params.filter { it.substringBefore('=').lowercase() !in SSL_PARAMS }
        return (kept + "sslmode=$SSL_MODE" + "sslrootcert=$caPath").joinToString(prefix = "$base?", separator = "&")
    }

    private data class Ref(val arn: String, val region: String, val key: String?)

    private fun parseRefs(raw: String): Map<String, Ref> {
        val root = try {
            mapper.readTree(raw)
        } catch (e: Exception) {
            // 중복 키는 Jackson 메시지로 구분한다. 메시지 원문은 옮기지 않는다.
            if (e.message?.contains("Duplicate", ignoreCase = true) == true) {
                fail(REFS_VARIABLE, "duplicate key")
            }
            fail(REFS_VARIABLE, "not valid JSON")
        }
        if (!root.isObject || root.size() == 0) fail(REFS_VARIABLE, "must be a non-empty JSON object")
        val refs = LinkedHashMap<String, Ref>()
        for (entry in root.properties()) {
            val property = entry.key
            val value = entry.value
            if (!value.isString) fail(property, "reference must be a string")
            refs[property] = parseRef(property, value.asString())
        }
        return refs
    }

    private fun parseRef(property: String, text: String): Ref {
        val match = REF_PATTERN.matchEntire(text) ?: fail(property, "invalid secret reference")
        return Ref(arn = match.groupValues[1], region = match.groupValues[2], key = match.groupValues[3].ifEmpty { null })
    }

    private fun valueOf(property: String, secretString: String, key: String?): String {
        if (secretString.isEmpty()) fail(property, "secret is empty")
        if (key == null) return secretString
        val node: JsonNode = try {
            mapper.readTree(secretString)
        } catch (_: Exception) {
            fail(property, "secret is not a JSON object")
        }
        val field = node.get(key)
        if (field == null || !field.isString || field.asString().isEmpty()) {
            fail(property, "JSON key is missing or empty")
        }
        return field.asString()
    }

    /** 오류 문구에는 속성 이름과 짧은 사유만 담는다. 값·ARN·URL·응답 본문은 담지 않는다. */
    private fun fail(subject: String, reason: String): Nothing =
        throw ProtectedValueException("protected value load stopped at [$subject]: $reason")

    companion object {
        const val LAMBDA_PROFILE = "lambda"
        val FORBIDDEN_PROFILES = setOf("dev", "local", "test")

        const val DB_URL_PROPERTY = "spring.datasource.url"
        const val JDBC_PREFIX = "jdbc:postgresql://"
        const val SSL_MODE = "verify-full"

        /** Lambda zip 루트에 들어가는 RDS CA 번들(docker/rds-ap-northeast-2-bundle.pem, SHA-256 913fb5b8…b229). */
        const val LAMBDA_RDS_CA_PATH = "/var/task/rds-ca.pem"
        private val SSL_PARAMS = setOf("sslmode", "sslrootcert")
        private val SSL_BYPASS_PARAMS = setOf(
            "ssl", "sslfactory", "sslfactoryarg", "sslhostnameverifier", "socketfactory", "socketfactoryarg",
        )

        private const val DB_OVERRIDE_REASON = "DB connection override is not allowed"
        private const val DATASOURCE_KEY = "springdatasource"
        private const val HIKARI_KEY = "hikari"
        private const val DATA_SOURCE_PROPERTIES_KEY = "datasourceproperties"

        /** 정규화된 키(소문자·영숫자만)에서 Hikari가 URL·자격·드라이버를 덮는 이름들. */
        private val HIKARI_FORBIDDEN = setOf(
            "jdbcurl", "password", "username", "user", "datasourceclassname", "datasourcejndi", "driverclassname",
        )
        private val DATA_SOURCE_PROPERTIES_FORBIDDEN = setOf("password", "user", "username", "url")

        /** Spring DataSource 최상위에서 다른 드라이버·구현·JNDI로 바꾸는 이름. */
        private val TOP_LEVEL_FORBIDDEN = setOf("driverclassname", "type", "jndiname")

        /**
         * 이름이 DB 연결을 바꾸는지 판정한다. 점·하이픈·밑줄 차이와 대소문자를 무시한다.
         * 막는 대상: Hikari의 jdbc-url·비밀번호·사용자·데이터소스 클래스·JNDI·드라이버, data-source-properties의 ssl* 전부와
         * password·user·username·url, 최상위 driver-class-name·type·jndi-name·xa.*.
         */
        internal fun isForbiddenDbOverride(name: String): Boolean {
            val key = name.lowercase().filter { it.isLetterOrDigit() }
            if (!key.startsWith(DATASOURCE_KEY)) return false
            val rest = key.removePrefix(DATASOURCE_KEY)
            if (rest.startsWith(HIKARI_KEY)) {
                val hikari = rest.removePrefix(HIKARI_KEY)
                if (hikari in HIKARI_FORBIDDEN) return true
                if (hikari.startsWith(DATA_SOURCE_PROPERTIES_KEY)) {
                    val tail = hikari.removePrefix(DATA_SOURCE_PROPERTIES_KEY)
                    return tail.startsWith("ssl") || tail.startsWith("socketfactory") || tail in DATA_SOURCE_PROPERTIES_FORBIDDEN
                }
                return false
            }
            return rest in TOP_LEVEL_FORBIDDEN || rest.startsWith("xa")
        }

        /** 비밀 읽기 전체 예산. 호출 수와 무관하게 이 시간을 넘지 않는다. */
        val TOTAL_READ_BUDGET: Duration = Duration.ofSeconds(5)

        /**
         * 시험 전용 주입점: 신뢰할 CA 경로를 시험 CA로 바꾼다(RPL-637 TLS 시험). 운영 코드 경로에서는 null이다.
         * 환경변수나 Spring 속성으로는 바꿀 수 없다. 시험이 끝나면 null로 되돌린다.
         */
        @Volatile
        var trustedCaPathForTests: String? = null

        /** 시험 전용 주입점. 운영 산출물에서는 null 이어야 하며, 시험이 가짜 읽기 구현을 넣을 때만 값을 둔다. */
        @Volatile
        var readerOverride: SecretStringReader? = null
        const val REFS_VARIABLE = "APP_PROTECTED_VALUE_REFS"
        const val SOURCE_NAME = "labs.ranikun.finance.lambda.protected-values"

        /** 필수 비밀: 없으면 시작하지 않는다. */
        val REQUIRED_PROPERTIES = listOf("finance.auth.trusted-context.service-secret", "spring.datasource.password")

        private val REF_PATTERN = Regex(
            """(arn:aws(?:-[a-z]+)*:secretsmanager:([a-z]{2}(?:-[a-z]+)+-\d):\d{12}:secret:[^#\s]+)(?:#([^#\s]+))?""",
        )
    }
}

class ProtectedValueException(message: String) : IllegalStateException(message)
