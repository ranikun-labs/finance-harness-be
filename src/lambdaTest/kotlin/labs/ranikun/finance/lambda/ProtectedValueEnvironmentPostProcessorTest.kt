package labs.ranikun.finance.lambda

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import java.time.Duration

/**
 * 보호 값 로더와 DB TLS 확정 시험(RPL-637). 가짜 읽기 구현을 쓰므로 AWS와 Docker가 필요 없다.
 * 시험 목표: 성공 경로, 같은 비밀 한 번 조회, 필수 값 누락 거절, 중복 키 거절, 프로필 조합 거절,
 * 전체 제한 시간 초과 거절, DB TLS 약화·우회 거절, 오류 문구에 값·ARN·URL·응답 본문이 없음.
 */
class ProtectedValueEnvironmentPostProcessorTest {

    private val arnTrusted = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:test/trusted"
    private val arnDb = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:test/db"
    private val arnThird = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:test/third"
    private val trustedValue = "fixture-trusted-value-0123456789-abcdefghij"
    private val dbPassword = "fixture-db-password-zyxwvutsrq"
    private val plainUrl = "jdbc:postgresql://db.example.internal:5432/finance"
    private val verifiedUrl = "$plainUrl?sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem"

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
    fun duplicateKeysInRefsStopStartupAndTheSecondValueDoesNotSilentlyWin() {
        // 실패 전: Jackson 기본 동작은 마지막 값만 남겨 시작이 조용히 성공했다.
        val json = """{"finance.auth.trusted-context.service-secret":"$arnTrusted",""" +
            """"finance.auth.trusted-context.service-secret":"$arnDb","spring.datasource.password":"$arnDb#password"}"""
        val reader = FakeReader(mapOf(arnTrusted to trustedValue, arnDb to """{"password":"$dbPassword"}"""))
        val env = lambdaEnvironment(json)
        assertThatThrownBy { run(reader, env) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("duplicate")
            .hasMessageNotContaining(arnTrusted)
            .hasMessageNotContaining(arnDb)
        assertThat(reader.calls).describedAs("no read after duplicate detection").isEmpty()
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
    fun lambdaCombinedWithDevLocalOrTestStopsStartupBeforeAnyRead() {
        for (other in listOf("dev", "local", "test")) {
            val reader = FakeReader(mapOf(arnTrusted to trustedValue, arnDb to """{"password":"$dbPassword"}"""))
            val env = lambdaEnvironment(
                refs(
                    "finance.auth.trusted-context.service-secret" to "$arnTrusted",
                    "spring.datasource.password" to "$arnDb#password",
                ),
            )
            env.setActiveProfiles("lambda", other)
            assertThatThrownBy { run(reader, env) }
                .describedAs(other)
                .isInstanceOf(ProtectedValueException::class.java)
                .hasMessageContaining("lambda cannot be combined")
            assertThat(reader.calls).describedAs("no read for $other").isEmpty()
        }
    }

    @Test
    fun wholeSecretReadStepSharesOneTimeBudget() {
        // 실패 전: 호출마다 제한만 있고 전체 예산이 없어 세 번째 읽기 뒤에도 시작이 계속됐다.
        var now = 0L
        val reader = ClockedReader(step = 400_000_000L, advance = { now += it })
        val env = lambdaEnvironment(
            refs(
                "finance.auth.trusted-context.service-secret" to "$arnTrusted",
                "spring.datasource.password" to "$arnDb#password",
                "app.third" to "$arnThird",
            ),
        )
        val error = catchThrowable {
            ProtectedValueEnvironmentPostProcessor(
                readerFactory = { reader },
                totalBudget = Duration.ofSeconds(1),
                clock = { now },
            ).postProcessEnvironment(env, SpringApplication())
        }
        assertThat(error).isInstanceOf(ProtectedValueException::class.java)
        assertThat(error.message).contains("total time limit")
        assertThat(reader.timeouts).hasSize(3)
        assertThat(reader.timeouts[1]).isLessThan(reader.timeouts[0])
        assertThat(reader.timeouts[0]).isLessThanOrEqualTo(Duration.ofSeconds(1))
    }

    @Test
    fun totalBudgetDefaultIsFiveSeconds() {
        assertThat(ProtectedValueEnvironmentPostProcessor.TOTAL_READ_BUDGET).isEqualTo(Duration.ofSeconds(5))
    }

    @Test
    fun dbUrlWithoutSslParametersIsPinnedToVerifyFullAndTheBundledCa() {
        val env = lambdaEnvironment(defaultRefs(), url = plainUrl)
        run(defaultReader(), env)
        assertThat(env.getProperty("spring.datasource.url")).isEqualTo(verifiedUrl)
    }

    @Test
    fun dbUrlAlreadyPinnedIsAccepted() {
        val env = lambdaEnvironment(defaultRefs(), url = verifiedUrl)
        run(defaultReader(), env)
        assertThat(env.getProperty("spring.datasource.url")).isEqualTo(verifiedUrl)
    }

    @Test
    fun weakerSslModeIsRejected() {
        for (mode in listOf("disable", "allow", "prefer", "require", "verify-ca")) {
            val env = lambdaEnvironment(defaultRefs(), url = "$plainUrl?sslmode=$mode")
            assertRejectsUrl(env, "sslmode")
        }
    }

    @Test
    fun otherCaPathIsRejected() {
        val env = lambdaEnvironment(defaultRefs(), url = "$plainUrl?sslmode=verify-full&sslrootcert=/tmp/other.pem")
        assertRejectsUrl(env, "sslrootcert")
    }

    @Test
    fun sslBypassParametersAreRejected() {
        for (param in listOf("ssl=false", "ssl=true", "sslfactory=org.postgresql.ssl.NonValidatingFactory", "sslhostnameverifier=x.Any")) {
            val env = lambdaEnvironment(defaultRefs(), url = "$plainUrl?sslmode=verify-full&$param")
            assertRejectsUrl(env, "SSL override")
        }
    }

    @Test
    fun duplicateSslParameterIsRejected() {
        val env = lambdaEnvironment(defaultRefs(), url = "$plainUrl?sslmode=verify-full&sslmode=disable")
        assertRejectsUrl(env, "duplicate SSL")
    }

    @Test
    fun missingDbUrlStopsStartup() {
        val env = lambdaEnvironment(defaultRefs(), url = null)
        assertRejectsUrl(env, "missing or unresolved")
    }

    @Test
    fun nonPostgresUrlIsRejected() {
        val env = lambdaEnvironment(defaultRefs(), url = "jdbc:mysql://db.example.internal:3306/finance")
        assertRejectsUrl(env, "jdbc:postgresql")
    }

    @Test
    fun doesNothingOutsideTheLambdaProfile() {
        val env = StandardEnvironment()
        run(FakeReader(emptyMap()), env)
        assertThat(env.getProperty("finance.auth.trusted-context.service-secret")).isNull()
        assertThat(env.getProperty("spring.datasource.url")).isNull()
    }

    /** 시험 CA 주입점은 코드에서만 바뀐다. 바뀐 뒤에는 그 경로만 허용되고, 운영 기본 경로는 거절된다. */
    @Test
    fun testCaInjectionAcceptsOnlyTheInjectedPath() {
        val injected = "/tmp/finance-test-ca.pem"
        ProtectedValueEnvironmentPostProcessor.trustedCaPathForTests = injected
        try {
            val accepted = lambdaEnvironment(defaultRefs(), url = "$plainUrl?sslmode=verify-full&sslrootcert=$injected")
            run(defaultReader(), accepted)
            assertThat(accepted.getProperty("spring.datasource.url")).isEqualTo("$plainUrl?sslmode=verify-full&sslrootcert=$injected")

            val defaultPath = lambdaEnvironment(defaultRefs(), url = "$plainUrl?sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem")
            assertRejectsUrl(defaultPath, "sslrootcert")
        } finally {
            ProtectedValueEnvironmentPostProcessor.trustedCaPathForTests = null
        }
        assertThat(ProtectedValueEnvironmentPostProcessor.trustedCaPathForTests).isNull()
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

    private fun assertRejectsUrl(env: StandardEnvironment, reasonPart: String) {
        val error = catchThrowable { run(defaultReader(), env) }
        assertThat(error).describedAs(reasonPart).isInstanceOf(ProtectedValueException::class.java)
        assertThat(error.message.orEmpty())
            .describedAs(reasonPart)
            .contains(reasonPart)
            .doesNotContain("db.example.internal", "verify-full&sslrootcert=/tmp", dbPassword)
    }

    private fun defaultRefs(): String = refs(
        "finance.auth.trusted-context.service-secret" to "$arnTrusted",
        "spring.datasource.password" to "$arnDb#password",
    )

    private fun defaultReader() = FakeReader(
        mapOf(arnTrusted to trustedValue, arnDb to """{"password":"$dbPassword"}"""),
    )

    private fun lambdaEnvironment(refsJson: String?, url: String? = plainUrl): StandardEnvironment {
        val env = StandardEnvironment()
        env.setActiveProfiles("lambda")
        val values = HashMap<String, Any>()
        if (refsJson != null) values[ProtectedValueEnvironmentPostProcessor.REFS_VARIABLE] = refsJson
        if (url != null) values["spring.datasource.url"] = url
        env.propertySources.addFirst(MapPropertySource("test-env", values))
        return env
    }

    private fun refs(vararg pairs: Pair<String, String>): String =
        pairs.joinToString(prefix = "{", postfix = "}") { (name, ref) -> "\"$name\":\"$ref\"" }

    private class FakeReader(
        private val values: Map<String, String>,
        private val failing: Map<String, RuntimeException> = emptyMap(),
    ) : SecretStringReader {
        val calls = mutableListOf<String>()

        override fun read(secretArn: String, region: String, timeout: Duration): String? {
            calls += secretArn
            failing[secretArn]?.let { throw it }
            return values[secretArn]
        }
    }

    /** 호출마다 가상 시계를 [step]만큼 흘려보낸다. 받은 제한 시간을 기록한다. */
    private class ClockedReader(
        private val step: Long,
        private val advance: (Long) -> Unit,
    ) : SecretStringReader {
        val timeouts = mutableListOf<Duration>()

        override fun read(secretArn: String, region: String, timeout: Duration): String? {
            timeouts += timeout
            advance(step)
            return """{"password":"fixture"}"""
        }
    }

    private class SecretAccessDenied(message: String) : RuntimeException(message)
}
