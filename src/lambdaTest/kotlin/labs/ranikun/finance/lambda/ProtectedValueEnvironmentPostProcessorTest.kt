package labs.ranikun.finance.lambda

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

/**
 * 보호 값 로더 시험(RPL-637). 가짜 읽기 구현을 쓰므로 AWS와 Docker가 필요 없다.
 * 시험 목표: 성공 경로, 같은 비밀 한 번 조회, 필수 값 누락 거절, 오류 문구에 값·ARN·응답 본문이 없음.
 */
class ProtectedValueEnvironmentPostProcessorTest {

    private val arnTrusted = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:test/trusted"
    private val arnDb = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:test/db"
    private val trustedValue = "fixture-trusted-value-0123456789-abcdefghij"
    private val dbPassword = "fixture-db-password-zyxwvutsrq"

    @Test
    fun readsEachSecretOnceAndPutsTheValuesAtTheHighestPrecedence() {
        val reader = FakeReader(
            mapOf(
                arnTrusted to trustedValue,
                arnDb to """{"password":"$dbPassword","user":"fixture-user"}""",
            ),
        )
        val env = lambdaEnvironment(
            refs(
                "finance.auth.trusted-context.service-secret" to "$arnTrusted",
                "spring.datasource.password" to "$arnDb#password",
                "app.repeated" to "$arnTrusted",
            ),
        )
        env.propertySources.addLast(MapPropertySource("lower", mapOf("spring.datasource.password" to "lower-value")))

        run(reader, env)

        assertThat(env.getProperty("finance.auth.trusted-context.service-secret")).isEqualTo(trustedValue)
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo(dbPassword)
        assertThat(reader.calls.count { it == arnTrusted }).describedAs("same secret read once").isEqualTo(1)
        assertThat(reader.calls.count { it == arnDb }).isEqualTo(1)
    }

    @Test
    fun missingRefsVariableStopsStartupWithoutLeakingAnything() {
        val env = lambdaEnvironment(null)
        assertThatThrownBy { run(FakeReader(emptyMap()), env) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining(ProtectedValueEnvironmentPostProcessor.REFS_VARIABLE)
    }

    @Test
    fun aRequiredSecretNotDeclaredStopsStartup() {
        val env = lambdaEnvironment(refs("spring.datasource.password" to "$arnDb#password"))
        assertThatThrownBy { run(FakeReader(mapOf(arnDb to """{"password":"$dbPassword"}""")), env) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("finance.auth.trusted-context.service-secret")
    }

    @Test
    fun badInputsStopStartupAndTheMessageOnlyNamesTheProperty() {
        val cases = linkedMapOf(
            "not json" to """{"finance.auth.trusted-context.service-secret": "$arnTrusted", """,
            "empty object" to "{}",
            "non-string reference" to """{"finance.auth.trusted-context.service-secret": 5}""",
            "invalid ARN" to """{"finance.auth.trusted-context.service-secret": "not-an-arn-$trustedValue"}""",
            "key missing" to """{"finance.auth.trusted-context.service-secret": "$arnDb#absent", "spring.datasource.password": "$arnDb#password"}""",
            "secret not JSON with key" to """{"finance.auth.trusted-context.service-secret": "$arnTrusted#value", "spring.datasource.password": "$arnDb#password"}""",
        )
        val reader = FakeReader(
            mapOf(
                arnTrusted to trustedValue,
                arnDb to """{"password":"$dbPassword"}""",
            ),
        )
        for ((name, json) in cases) {
            val env = lambdaEnvironment(json)
            val error = catchThrowable { run(reader, env) }
            assertThat(error).describedAs(name).isInstanceOf(ProtectedValueException::class.java)
            assertThat(error.message.orEmpty())
                .describedAs(name)
                .doesNotContain(trustedValue, dbPassword, arnTrusted, arnDb, "not-an-arn")
        }
    }

    @Test
    fun emptySecretValueStopsStartup() {
        val env = lambdaEnvironment(
            refs(
                "finance.auth.trusted-context.service-secret" to "$arnTrusted",
                "spring.datasource.password" to "$arnDb#password",
            ),
        )
        val reader = FakeReader(mapOf(arnTrusted to "", arnDb to """{"password":"$dbPassword"}"""))
        assertThatThrownBy { run(reader, env) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("finance.auth.trusted-context.service-secret")
            .hasMessageNotContaining(arnTrusted)
    }

    @Test
    fun accessFailureStopsStartupAndOnlyNamesTheExceptionClass() {
        val env = lambdaEnvironment(
            refs(
                "finance.auth.trusted-context.service-secret" to "$arnTrusted",
                "spring.datasource.password" to "$arnDb#password",
            ),
        )
        val reader = FakeReader(
            mapOf(arnDb to """{"password":"$dbPassword"}"""),
            failing = mapOf(arnTrusted to SecretAccessDenied("denied for $arnTrusted with $trustedValue")),
        )
        assertThatThrownBy { run(reader, env) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("finance.auth.trusted-context.service-secret")
            .hasMessageContaining("SecretAccessDenied")
            .hasMessageNotContaining(arnTrusted)
            .hasMessageNotContaining(trustedValue)
    }

    @Test
    fun doesNothingOutsideTheLambdaProfile() {
        val env = StandardEnvironment()
        run(FakeReader(emptyMap()), env)
        assertThat(env.getProperty("finance.auth.trusted-context.service-secret")).isNull()
    }

    // ----- helpers ---------------------------------------------------------------------------

    private fun run(reader: SecretStringReader, env: StandardEnvironment) {
        ProtectedValueEnvironmentPostProcessor.readerOverride = reader
        try {
            ProtectedValueEnvironmentPostProcessor().postProcessEnvironment(env, SpringApplication())
        } finally {
            ProtectedValueEnvironmentPostProcessor.readerOverride = null
        }
    }

    private fun lambdaEnvironment(refsJson: String?): StandardEnvironment {
        val env = StandardEnvironment()
        env.setActiveProfiles("lambda")
        if (refsJson != null) {
            env.propertySources.addFirst(
                MapPropertySource("test-env", mapOf(ProtectedValueEnvironmentPostProcessor.REFS_VARIABLE to refsJson)),
            )
        }
        return env
    }

    private fun refs(vararg pairs: Pair<String, String>): String =
        pairs.joinToString(prefix = "{", postfix = "}") { (name, ref) -> "\"$name\":\"$ref\"" }

    private class FakeReader(
        private val values: Map<String, String>,
        private val failing: Map<String, RuntimeException> = emptyMap(),
    ) : SecretStringReader {
        val calls = mutableListOf<String>()

        override fun read(secretArn: String, region: String): String? {
            calls += secretArn
            failing[secretArn]?.let { throw it }
            return values[secretArn]
        }
    }

    private class SecretAccessDenied(message: String) : RuntimeException(message)
}
