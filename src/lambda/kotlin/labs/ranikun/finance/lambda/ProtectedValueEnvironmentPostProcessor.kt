package labs.ranikun.finance.lambda

import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * Lambda 시작 시 보호 값(비밀)을 Secrets Manager에서 읽어 Spring 속성으로 등록한다(RPL-637).
 *
 * 고정 계약: 환경변수 `APP_PROTECTED_VALUE_REFS` = JSON 객체 `{"<Spring 속성 이름>": "<ARN>" 또는 "<ARN>#<JSON 키>"}`.
 * - 읽은 값은 가장 높은 우선순위 속성원으로 들어간다.
 * - 같은 비밀(ARN)은 한 번만 조회한다.
 * - 오류(JSON 아님, 빈 값, 잘못된 ARN, 권한 거절, 시간 초과 등)는 시작을 멈춘다.
 *   오류 문구에는 속성 이름과 오류 종류(클래스 이름·짧은 사유)만 남기고, 값·ARN·응답 본문은 남기지 않는다.
 * - `lambda` 프로필에서만 동작한다. ECS 등 다른 실행에는 영향이 없다.
 *
 * 필수 비밀: 아래 목록은 `APP_PROTECTED_VALUE_REFS`에 있어야 한다. 없으면 시작하지 않는다.
 */
class ProtectedValueEnvironmentPostProcessor(
    private val readerFactory: () -> SecretStringReader = { readerOverride ?: AwsSecretStringReader() },
) : EnvironmentPostProcessor {

    private val mapper = JsonMapper.builder().build()

    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        if (LAMBDA_PROFILE !in environment.activeProfiles) return

        val rawRefs = environment.getProperty(REFS_VARIABLE)
            ?: fail(REFS_VARIABLE, "missing")
        val refs = parseRefs(rawRefs)
        for (required in REQUIRED_PROPERTIES) {
            if (required !in refs) fail(required, "not declared in $REFS_VARIABLE")
        }

        // 같은 비밀은 한 번만 조회한다. 읽은 문자열은 이 호출 안에서만 쓰고 버린다.
        val reader by lazy { readerFactory() }
        val secretStrings = HashMap<String, String>()
        val resolved = LinkedHashMap<String, String>()
        for ((property, ref) in refs) {
            val secretString = secretStrings.getOrPut(ref.arn) {
                try {
                    reader.read(ref.arn, ref.region)
                } catch (e: Exception) {
                    fail(property, "read failed: ${e::class.java.simpleName}")
                } ?: fail(property, "secret has no string value")
            }
            resolved[property] = valueOf(property, secretString, ref.key)
        }
        if (resolved.values.any { it.isBlank() }) fail("protected values", "blank value")

        environment.propertySources.addFirst(MapPropertySource(SOURCE_NAME, resolved.toMap()))
    }

    private data class Ref(val arn: String, val region: String, val key: String?)

    private fun parseRefs(raw: String): Map<String, Ref> {
        val root = try {
            mapper.readTree(raw)
        } catch (_: Exception) {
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

    /** 오류 문구에는 속성 이름과 짧은 사유만 담는다. 값·ARN·응답 본문은 담지 않는다. */
    private fun fail(subject: String, reason: String): Nothing =
        throw ProtectedValueException("protected value load stopped at [$subject]: $reason")

    companion object {
        const val LAMBDA_PROFILE = "lambda"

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
