package labs.ranikun.finance.lambda

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import java.time.Duration

/**
 * SSM Parameter Store 참조 시험(RPL-636). AWS와 Docker가 필요 없다(가짜 SSM·Secrets Manager 구현).
 * 목표: Secrets Manager와 SSM 혼합, 10개 초과 분할, 중복 1회 조회, 누락·무효·빈 값·자리표시·String 형식 거절,
 * #key 거절, 전체 제한 시간 공유, 권한 거절, 오류 문구에 값·이름·ARN·계정이 없음.
 */
class SsmReferenceTest {

    private val arnTrusted = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:test/trusted"
    private val arnDb = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:test/db"
    private val trustedValue = "fixture-trusted-value-0123456789-abcdefghij"
    private val dbPassword = "fixture-db-password-zyxwvutsrq"
    private val ssmValue = "fixture-ssm-value-0123456789-abcdefgh"
    private val plainUrl = "jdbc:postgresql://db.example.internal:5432/finance"

    private fun ssmArn(key: String, region: String = "ap-northeast-2") =
        "arn:aws:ssm:$region:123456789012:parameter/ranikun/dev/svc/$key"

    /** 요청 항목은 ARN이므로 기본 리전·계정의 ARN을 돌려준다. */
    private fun ssmName(key: String) = ssmArn(key)

    private fun refs(vararg pairs: Pair<String, String>): String =
        pairs.joinToString(prefix = "{", postfix = "}") { (name, ref) -> "\"$name\":\"$ref\"" }

    private fun baseRefs(vararg extra: Pair<String, String>): Array<Pair<String, String>> = arrayOf(
        "finance.auth.trusted-context.service-secret" to arnTrusted,
        "spring.datasource.password" to "$arnDb#password",
        *extra,
    )

    private fun env(refsJson: String): StandardEnvironment {
        val env = StandardEnvironment()
        env.setActiveProfiles("lambda")
        env.propertySources.addFirst(
            MapPropertySource(
                "test-env",
                mapOf(
                    ProtectedValueEnvironmentPostProcessor.REFS_VARIABLE to refsJson,
                    "spring.datasource.url" to plainUrl,
                ),
            ),
        )
        return env
    }

    private fun secrets() = FakeSecrets(
        mapOf(arnTrusted to trustedValue, arnDb to """{"password":"$dbPassword"}"""),
    )

    private fun processor(
        ssm: FakeSsm,
        secrets: FakeSecrets = secrets(),
        budget: Duration = Duration.ofSeconds(5),
        clock: () -> Long = System::nanoTime,
    ) = ProtectedValueEnvironmentPostProcessor(
        readerFactory = { secrets },
        ssmReaderFactory = { ssm },
        totalBudget = budget,
        clock = clock,
    )

    private fun ok(name: String, value: String = ssmValue, type: String = "SecureString") =
        SsmParameterValue(name, type, value)

    @Test
    fun mixedSecretsManagerAndSsmReferencesResolveAtHighestPrecedence() {
        val ssm = FakeSsm(mapOf(ssmName("api-key") to ok(ssmName("api-key"))))
        val env = env(refs(*baseRefs("app.api-key" to ssmArn("api-key"))))
        processor(ssm).postProcessEnvironment(env, SpringApplication())

        assertThat(env.getProperty("finance.auth.trusted-context.service-secret")).isEqualTo(trustedValue)
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo(dbPassword)
        assertThat(env.getProperty("app.api-key")).isEqualTo(ssmValue)
        assertThat(ssm.calls).containsExactly(listOf(ssmName("api-key")))
    }

    @Test
    fun moreThanTenNamesAreSplitIntoBatchesOfAtMostTen() {
        val keys = (0..10).map { "p$it" }
        val ssm = FakeSsm(keys.associate { ssmName(it) to ok(ssmName(it)) })
        val env = env(refs(*baseRefs(*keys.map { "app.$it" to ssmArn(it) }.toTypedArray())))
        processor(ssm).postProcessEnvironment(env, SpringApplication())

        assertThat(ssm.calls.map { it.size }).containsExactly(10, 1)
        assertThat(keys.all { env.getProperty("app.$it") == ssmValue }).isTrue()
    }

    @Test
    fun sameParameterIsLookedUpOnlyOnce() {
        val ssm = FakeSsm(mapOf(ssmName("shared") to ok(ssmName("shared"))))
        val env = env(refs(*baseRefs("app.one" to ssmArn("shared"), "app.two" to ssmArn("shared"))))
        processor(ssm).postProcessEnvironment(env, SpringApplication())

        assertThat(ssm.calls).containsExactly(listOf(ssmName("shared")))
        assertThat(env.getProperty("app.one")).isEqualTo(ssmValue)
        assertThat(env.getProperty("app.two")).isEqualTo(ssmValue)
    }

    /** 응답은 요청 순서가 아니다(알파벳 순서로 돌아올 수 있다). 값은 이름으로만 대응해야 한다. */
    @Test
    fun responseOrderDoesNotDecideWhichValueGoesToWhichProperty() {
        val a = ssmName("a-key")
        val z = ssmName("z-key")
        // 요청은 z 다음 a, 응답 맵 삽입 순서는 a 다음 z로 섞는다. 위치로 짝지으면 값이 바뀐다.
        val ssm = FakeSsm(linkedMapOf(a to ok(a, value = "value-of-a-0123456789abcdef"), z to ok(z, value = "value-of-z-0123456789abcdef")))
        val env = env(refs(*baseRefs("app.z" to ssmArn("z-key"), "app.a" to ssmArn("a-key"))))
        processor(ssm).postProcessEnvironment(env, SpringApplication())
        assertThat(env.getProperty("app.a")).isEqualTo("value-of-a-0123456789abcdef")
        assertThat(env.getProperty("app.z")).isEqualTo("value-of-z-0123456789abcdef")
    }

    /** 수정 전 확인용: 참조 계정이 실행 계정과 다르면 거절해야 한다. 수정 전에는 계정을 버려 통과한다. */
    @Test
    fun referenceAccountMustMatchTheReturnedParameterAccount() {
        val name = ssmName("acct")
        val ssm = FakeSsm(mapOf(name to ok(name)))
        val env = env(refs(*baseRefs("app.key" to "arn:aws:ssm:ap-northeast-2:999999999999:parameter/ranikun/dev/svc/acct")))
        assertThatThrownBy { processor(ssm).postProcessEnvironment(env, SpringApplication()) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("app.key")
    }

    @Test
    fun missingFromResponseStopsStartupAndNamesOnlyTheProperty() {
        val ssm = FakeSsm(emptyMap())
        val env = env(refs(*baseRefs("app.key" to ssmArn("absent"))))
        assertThatThrownBy { processor(ssm).postProcessEnvironment(env, SpringApplication()) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("app.key")
            .hasMessageContaining("missing in response")
            .hasMessageNotContaining(ssmName("absent"))
    }

    @Test
    fun invalidParameterStopsStartup() {
        val ssm = FakeSsm(emptyMap(), invalid = setOf(ssmName("bad")))
        val env = env(refs(*baseRefs("app.key" to ssmArn("bad"))))
        assertThatThrownBy { processor(ssm).postProcessEnvironment(env, SpringApplication()) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("app.key")
            .hasMessageNotContaining(ssmName("bad"))
    }

    @Test
    fun plainStringTypeIsRejected() {
        val name = ssmName("plain")
        val ssm = FakeSsm(mapOf(name to ok(name, type = "String")))
        val env = env(refs(*baseRefs("app.key" to ssmArn("plain"))))
        assertThatThrownBy { processor(ssm).postProcessEnvironment(env, SpringApplication()) }
            .hasMessageContaining("SecureString")
            .hasMessageContaining("app.key")
            .hasMessageNotContaining(ssmValue)
    }

    @Test
    fun emptyAndPlaceholderValuesAreRejected() {
        val cases = listOf("", "   ", "PLACEHOLDER_CHANGE_ME", "PLACEHOLDER", "REPLACE_ME")
        for (value in cases) {
            val name = ssmName("v")
            val ssm = FakeSsm(mapOf(name to ok(name, value = value)))
            val env = env(refs(*baseRefs("app.key" to ssmArn("v"))))
            assertThatThrownBy { processor(ssm).postProcessEnvironment(env, SpringApplication()) }
                .describedAs("value case")
                .isInstanceOf(ProtectedValueException::class.java)
                .hasMessageContaining("app.key")
                .hasMessageNotContaining(value.ifEmpty { "x-never" })
        }
    }

    @Test
    fun keySuffixIsRejectedForParameters() {
        val ssm = FakeSsm(emptyMap())
        val env = env(refs(*baseRefs("app.key" to "${ssmArn("json")}#field")))
        assertThatThrownBy { processor(ssm).postProcessEnvironment(env, SpringApplication()) }
            .hasMessageContaining("invalid parameter reference")
            .hasMessageContaining("app.key")
        assertThat(ssm.calls).isEmpty()
    }

    @Test
    fun wholeReadStepSharesOneBudgetAcrossSsmCalls() {
        var now = 0L
        val names = listOf("a", "b", "c")
        val ssm = FakeSsm(
            mapOf(
                ssmArn("a", "ap-northeast-2") to ok(ssmArn("a", "ap-northeast-2")),
                ssmArn("b", "ap-northeast-1") to ok(ssmArn("b", "ap-northeast-1")),
                ssmArn("c", "us-east-1") to ok(ssmArn("c", "us-east-1")),
            ),
            onCall = { now += 400_000_000L },
        )
        val env = env(
            refs(
                *baseRefs(
                    "app.a" to ssmArn("a", "ap-northeast-2"),
                    "app.b" to ssmArn("b", "ap-northeast-1"),
                    "app.c" to ssmArn("c", "us-east-1"),
                ),
            ),
        )
        assertThatThrownBy {
            processor(ssm, budget = Duration.ofSeconds(1), clock = { now }).postProcessEnvironment(env, SpringApplication())
        }.hasMessageContaining("total time limit")
        assertThat(ssm.calls).hasSize(3)
        assertThat(ssm.budgets[1]).isLessThan(ssm.budgets[0])
    }

    @Test
    fun accessDeniedStopsStartupAndOnlyNamesTheExceptionClass() {
        val ssm = FakeSsm(
            emptyMap(),
            failure = SsmAccessDenied("denied for ${ssmArn("x")} account 123456789012 value $ssmValue"),
        )
        val env = env(refs(*baseRefs("app.key" to ssmArn("x"))))
        assertThatThrownBy { processor(ssm).postProcessEnvironment(env, SpringApplication()) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("app.key")
            .hasMessageContaining("SsmAccessDenied")
            .hasMessageNotContaining("123456789012")
            .hasMessageNotContaining(ssmValue)
            .hasMessageNotContaining(ssmName("x"))
    }

    @Test
    fun secretsManagerOnlyRunDoesNotCallSsm() {
        val ssm = FakeSsm(emptyMap())
        val env = env(refs(*baseRefs()))
        processor(ssm).postProcessEnvironment(env, SpringApplication())
        assertThat(ssm.calls).isEmpty()
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo(dbPassword)
    }

    /** 다른 계정의 응답 ARN은 요청한 참조와 다르므로 거절한다. */
    @Test
    fun responseFromAnotherAccountIsRejected() {
        val requested = ssmArn("k")
        val other = "arn:aws:ssm:ap-northeast-2:999999999999:parameter/ranikun/dev/svc/k"
        val ssm = FakeSsm(mapOf(requested to ok(other)))
        val env = env(refs(*baseRefs("app.key" to requested)))
        assertThatThrownBy { processor(ssm).postProcessEnvironment(env, SpringApplication()) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("app.key")
            .hasMessageNotContaining("999999999999")
            .hasMessageNotContaining(ssmValue)
    }

    /** 응답에 ARN이 없으면 대조할 수 없으므로 거절한다. */
    @Test
    fun responseWithoutArnIsRejected() {
        val requested = ssmArn("noarn")
        val ssm = FakeSsm(mapOf(requested to SsmParameterValue(null, "SecureString", ssmValue)))
        val env = env(refs(*baseRefs("app.key" to requested)))
        assertThatThrownBy { processor(ssm).postProcessEnvironment(env, SpringApplication()) }
            .hasMessageContaining("app.key")
            .hasMessageNotContaining(ssmValue)
    }

    /** 같은 이름이라도 계정이 다르면 별개다. 한쪽 값으로 다른 쪽을 채우지 않는다. */
    @Test
    fun sameNameInAnotherAccountIsNotFilledFromTheExecutingAccount() {
        val mine = "arn:aws:ssm:ap-northeast-2:123456789012:parameter/ranikun/dev/svc/shared"
        val theirs = "arn:aws:ssm:ap-northeast-2:999999999999:parameter/ranikun/dev/svc/shared"
        val ssm = FakeSsm(mapOf(mine to ok(mine)))
        val env = env(refs(*baseRefs("app.mine" to mine, "app.theirs" to theirs)))
        assertThatThrownBy { processor(ssm).postProcessEnvironment(env, SpringApplication()) }
            .hasMessageContaining("app.theirs")
            .hasMessageNotContaining("999999999999")
        assertThat(ssm.calls.flatten()).containsExactlyInAnyOrder(mine, theirs)
    }

    /** 같은 이름이 다른 리전이면 리전마다 따로 읽고 각 속성에 자기 값을 준다. */
    @Test
    fun sameNameInAnotherRegionGetsItsOwnValue() {
        val east = "arn:aws:ssm:ap-northeast-2:123456789012:parameter/ranikun/dev/svc/region-key"
        val tokyo = "arn:aws:ssm:ap-northeast-1:123456789012:parameter/ranikun/dev/svc/region-key"
        val ssm = FakeSsm(
            mapOf(
                east to ok(east, value = "seoul-value-0123456789abcdefgh"),
                tokyo to ok(tokyo, value = "tokyo-value-0123456789abcdefgh"),
            ),
        )
        val env = env(refs(*baseRefs("app.seoul" to east, "app.tokyo" to tokyo)))
        processor(ssm).postProcessEnvironment(env, SpringApplication())
        assertThat(env.getProperty("app.seoul")).isEqualTo("seoul-value-0123456789abcdefgh")
        assertThat(env.getProperty("app.tokyo")).isEqualTo("tokyo-value-0123456789abcdefgh")
        assertThat(ssm.calls).hasSize(2)
    }

    /** 로그에 찍힐 수 있는 응답 객체의 문자열에는 값과 ARN이 없다. */
    @Test
    fun responseObjectsHideTheValueAndArnInToString() {
        val value = SsmParameterValue("arn:aws:ssm:ap-northeast-2:123456789012:parameter/x", "SecureString", ssmValue)
        assertThat(value.toString()).doesNotContain(ssmValue, "123456789012", "parameter/x")
        val batch = SsmBatchResult(mapOf("k" to value), setOf("bad"))
        assertThat(batch.toString()).doesNotContain(ssmValue, "123456789012", "parameter/x")
    }

    // ----- fakes -----------------------------------------------------------------------------

    private class SsmAccessDenied(message: String) : RuntimeException(message)

    private class FakeSecrets(private val values: Map<String, String>) : SecretStringReader {
        override fun read(secretArn: String, region: String, timeout: Duration): String? = values[secretArn]
    }

    private class FakeSsm(
        private val values: Map<String, SsmParameterValue>,
        private val invalid: Set<String> = emptySet(),
        private val failure: RuntimeException? = null,
        private val onCall: () -> Unit = {},
    ) : SecureParameterReader {
        val calls = mutableListOf<List<String>>()
        val budgets = mutableListOf<Duration>()

        override fun read(names: List<String>, region: String, timeout: Duration): SsmBatchResult {
            calls += names
            budgets += timeout
            onCall()
            failure?.let { throw it }
            // 실제 응답처럼 응답 ARN으로 키를 잡는다. 값에 다른 ARN이 있으면 요청한 ARN은 찾지 못한 것이다.
            return SsmBatchResult(
                parameters = names.mapNotNull { n -> values[n] }.filter { it.arn != null }.associateBy { it.arn!! },
                invalid = names.filter { it in invalid }.toSet(),
            )
        }
    }
}
