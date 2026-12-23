package labs.ranikun.finance.lambda

import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

/**
 * Lambda 시작 시 보호 값(비밀)과 DB 연결 TLS 설정을 확정한다(RPL-637, RPL-636).
 *
 * 1) 프로필: `lambda`는 `dev`·`local`·`test`와 함께 활성화되면 시작을 거절한다.
 * 2) DB 연결: `spring.datasource.url`은 `sslmode=verify-full`과 Lambda zip 루트의 RDS CA(`/var/task/rds-ca.pem`)를 쓴다.
 *    주소에 없으면 채우고, 더 약한 값이나 SSL 우회 파라미터가 있으면 거절한다.
 * 3) 비밀: 고정 계약 `APP_PROTECTED_VALUE_REFS` = JSON 객체 `{"<Spring 속성 이름>": "<참조>"}`.
 *    참조는 둘 중 하나다.
 *    - Secrets Manager: `arn:aws:secretsmanager:...` 또는 `...#<JSON 키>`.
 *    - SSM Parameter Store(SecureString): `arn:aws:ssm:<region>:<12자리 계정>:parameter/ranikun/<env>/<service>/<key>`. `#key`는 없다.
 *    - 같은 비밀·파라미터는 한 번만 조회한다. SSM은 GetParameters(WithDecryption)로 최대 10개씩 나눠 읽는다.
 *    - 중복 키는 거절한다. 모든 읽기가 하나의 전체 제한 시간(5초)을 공유한다.
 * 4) 오류 문구에는 속성 이름과 짧은 사유만 남긴다. 값·ARN·계정·URL·응답 본문·원인 예외는 남기지 않는다.
 *
 * `lambda` 프로필에서만 동작한다. ECS 등 다른 실행에는 영향이 없다.
 */
class ProtectedValueEnvironmentPostProcessor(
    private val readerFactory: () -> SecretStringReader = { readerOverride ?: AwsSecretStringReader() },
    private val ssmReaderFactory: () -> SecureParameterReader = { ssmReaderOverride ?: AwsSecureParameterReader() },
    private val totalBudget: Duration = TOTAL_READ_BUDGET,
    private val clock: () -> Long = System::nanoTime,
) : EnvironmentPostProcessor {

    private val mapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build()

    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        if (LAMBDA_PROFILE !in environment.activeProfiles) return
        rejectForbiddenProfiles(environment)

        val dbUrl = normalizedDbUrl(environment)

        val rawRefs = environment.getProperty(REFS_VARIABLE)
            ?: fail(REFS_VARIABLE, "missing")
        val refs = parseRefs(rawRefs)
        for (required in REQUIRED_PROPERTIES) {
            if (required !in refs) fail(required, "not declared in $REFS_VARIABLE")
        }

        val deadline = clock() + totalBudget.toNanos()
        val values = LinkedHashMap<String, String>()

        // Secrets Manager: 같은 비밀(ARN)은 한 번만 조회한다. 읽은 문자열은 이 호출 안에서만 쓰고 버린다.
        val reader by lazy { readerFactory() }
        val secretStrings = HashMap<String, String>()
        val ssmRefs = LinkedHashMap<String, ParamRef>()
        for ((property, ref) in refs) {
            if (ref is ParamRef) {
                ssmRefs[property] = ref
                continue
            }
            ref as SecretRef
            val secretString = secretStrings.getOrPut(ref.arn) {
                val budget = remainingBudget(deadline)
                val value = try {
                    reader.read(ref.arn, ref.region, budget)
                } catch (e: Exception) {
                    fail(property, "read failed: ${e::class.java.simpleName}")
                }
                checkNotOver(deadline)
                value ?: fail(property, "secret has no string value")
            }
            values[property] = valueOf(property, secretString, ref.key)
        }

        // SSM Parameter Store: 리전별로 같은 ARN은 한 번만, 한 번에 최대 10개씩 읽는다.
        readSsmParameters(ssmRefs, deadline, values)

        if (values.values.any { it.isBlank() }) fail("protected values", "blank value")

        values[DB_URL_PROPERTY] = dbUrl
        environment.propertySources.addFirst(MapPropertySource(SOURCE_NAME, values.toMap()))
    }

    private fun readSsmParameters(
        ssmRefs: Map<String, ParamRef>,
        deadline: Long,
        values: MutableMap<String, String>,
    ) {
        if (ssmRefs.isEmpty()) return
        val reader by lazy { ssmReaderFactory() }
        // 리전 → 파라미터 ARN → 이 ARN을 쓰는 속성들. ARN에는 계정이 포함되므로 다른 계정·리전은 서로 다른 항목이다.
        val byRegion = LinkedHashMap<String, LinkedHashMap<String, MutableList<String>>>()
        for ((property, ref) in ssmRefs) {
            byRegion.getOrPut(ref.region) { LinkedHashMap() }.getOrPut(ref.arn) { mutableListOf() }.add(property)
        }
        for ((region, propertiesByArn) in byRegion) {
            for (batch in propertiesByArn.keys.chunked(SSM_BATCH_SIZE)) {
                val firstProperty = propertiesByArn.getValue(batch.first()).first()
                val budget = remainingBudget(deadline)
                val result = try {
                    reader.read(batch, region, budget)
                } catch (e: Exception) {
                    fail(firstProperty, "read failed: ${e::class.java.simpleName}")
                }
                checkNotOver(deadline)
                // 응답은 요청 순서가 아니라 ARN으로 대응시킨다. 응답 ARN이 없거나 다르면 찾지 못한 것으로 거절한다.
                for (arn in batch) {
                    val properties = propertiesByArn.getValue(arn)
                    val property = properties.first()
                    if (arn in result.invalid) fail(property, "parameter invalid or not found")
                    val parameter = result.parameters[arn] ?: fail(property, "missing in response or ARN differs")
                    if (parameter.arn != arn) fail(property, "missing in response or ARN differs")
                    if (parameter.type != SECURE_STRING_TYPE) fail(property, "parameter is not a SecureString")
                    val value = parameter.value
                    if (value.isNullOrBlank()) fail(property, "parameter value is empty")
                    if (value.startsWith(PLACEHOLDER_PREFIX) || value == REPLACE_ME) {
                        fail(property, "parameter holds a placeholder value")
                    }
                    for (p in properties) values[p] = value
                }
            }
        }
    }

    /** 남은 시간을 돌려준다. 예산이 이미 없으면 시작을 멈춘다. */
    private fun remainingBudget(deadline: Long): Duration {
        val remaining = deadline - clock()
        if (remaining <= 0) fail("secret reads", "total time limit exceeded")
        return Duration.ofNanos(remaining)
    }

    /** 호출이 끝난 뒤 예산을 넘었으면 성공한 값이라도 시작을 멈춘다. */
    private fun checkNotOver(deadline: Long) {
        if (clock() > deadline) fail("secret reads", "total time limit exceeded")
    }

    private fun rejectForbiddenProfiles(environment: ConfigurableEnvironment) {
        val combined = environment.activeProfiles.filter { it in FORBIDDEN_PROFILES }
        if (combined.isNotEmpty()) fail("active profiles", "lambda cannot be combined with dev, local or test")
    }

    /** 운영은 항상 zip 루트 CA다. 시험 주입점은 코드에서만 바꾸며, 환경변수·속성으로는 바꿀 수 없다. */
    private fun rdsCaPath(): String = trustedCaPathForTests ?: LAMBDA_RDS_CA_PATH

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
        val caPath = rdsCaPath()
        val rootCert = params.firstOrNull { it.substringBefore('=').lowercase() == "sslrootcert" }?.substringAfter('=', "")
        if (rootCert != null && rootCert != caPath) {
            fail(DB_URL_PROPERTY, "sslrootcert must be the bundled RDS CA")
        }

        val kept = params.filter { it.substringBefore('=').lowercase() !in SSL_PARAMS }
        return (kept + "sslmode=$SSL_MODE" + "sslrootcert=$caPath").joinToString(prefix = "$base?", separator = "&")
    }

    private sealed interface Ref

    /** Secrets Manager 참조. */
    private data class SecretRef(val arn: String, val region: String, val key: String?) : Ref

    /** SSM Parameter Store 참조. [arn]은 참조 문자열 그대로다(계정 포함). 요청과 응답 대조에 이 값을 쓴다. */
    private data class ParamRef(val arn: String, val region: String) : Ref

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
        if (text.startsWith(ARN_PREFIX) && text.contains(SSM_ARN_MARKER)) {
            val match = SSM_REF_PATTERN.matchEntire(text) ?: fail(property, "invalid parameter reference")
            // 그룹 2(계정)는 ARN 전체에 포함되어 요청·응답 대조에 쓰인다. 계정을 따로 기록하지 않는다.
            return ParamRef(arn = text, region = match.groupValues[1])
        }
        val match = SECRET_REF_PATTERN.matchEntire(text) ?: fail(property, "invalid secret reference")
        return SecretRef(arn = match.groupValues[1], region = match.groupValues[2], key = match.groupValues[3].ifEmpty { null })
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

    /** 오류 문구에는 속성 이름과 짧은 사유만 담는다. 값·ARN·계정·URL·응답 본문은 담지 않는다. 원인 예외는 연결하지 않는다. */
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
        private val SSL_BYPASS_PARAMS = setOf("ssl", "sslfactory", "sslfactoryarg", "sslhostnameverifier")

        /** 비밀 읽기 전체 예산. Secrets Manager와 SSM 읽기가 함께 쓴다. 호출 수와 무관하게 이 시간을 넘지 않는다. */
        val TOTAL_READ_BUDGET: Duration = Duration.ofSeconds(5)

        /** SSM GetParameters 한 번의 최대 이름 수. */
        const val SSM_BATCH_SIZE = 10
        const val SECURE_STRING_TYPE = "SecureString"
        const val PLACEHOLDER_PREFIX = "PLACEHOLDER"
        const val REPLACE_ME = "REPLACE_ME"

        /**
         * 시험 전용 주입점: 신뢰할 CA 경로를 시험 CA로 바꾼다(RPL-637 TLS 시험). 운영 코드 경로에서는 null이다.
         * 환경변수나 Spring 속성으로는 바꿀 수 없다. 시험이 끝나면 null로 되돌린다.
         */
        @Volatile
        var trustedCaPathForTests: String? = null

        /** 시험 전용 주입점. 운영 산출물에서는 null 이어야 하며, 시험이 가짜 읽기 구현을 넣을 때만 값을 둔다. */
        @Volatile
        var readerOverride: SecretStringReader? = null

        /** 시험 전용 주입점(SSM). 운영 산출물에서는 null 이어야 한다. */
        @Volatile
        var ssmReaderOverride: SecureParameterReader? = null

        const val REFS_VARIABLE = "APP_PROTECTED_VALUE_REFS"
        const val SOURCE_NAME = "labs.ranikun.finance.lambda.protected-values"

        /** 필수 비밀: 없으면 시작하지 않는다. */
        val REQUIRED_PROPERTIES = listOf("finance.auth.trusted-context.service-secret", "spring.datasource.password")

        private const val ARN_PREFIX = "arn:aws"
        private const val SSM_ARN_MARKER = ":ssm:"

        private val SECRET_REF_PATTERN = Regex(
            """(arn:aws(?:-[a-z]+)*:secretsmanager:([a-z]{2}(?:-[a-z]+)+-\d):\d{12}:secret:[^#\s]+)(?:#([^#\s]+))?""",
        )

        /** 그룹 1: 리전, 그룹 2: 계정(사용하지 않는다·기록하지 않는다), 그룹 3: `ranikun/<env>/<service>/<key>`. */
        private val SSM_REF_PATTERN = Regex(
            """arn:aws(?:-[a-z]+)*:ssm:([a-z]{2}(?:-[a-z]+)+-\d):(\d{12}):parameter/(ranikun/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)""",
        )
    }
}

class ProtectedValueException(message: String) : IllegalStateException(message)
