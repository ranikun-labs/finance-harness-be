package labs.ranikun.finance.identity

import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import labs.ranikun.finance.identity.config.FinanceTrustedContextConfiguration
import labs.ranikun.finance.identity.web.FinanceTrustedContextFilter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Properties

/**
 * 신뢰 봉투 경계 강화 시험(RPL-645).
 * 원칙: 공개로 명시한 경로(현재 `/error` 하나)를 뺀 모든 요청은 신원 봉투를 검사한다.
 * 비정상 경로와 중복된 신원 헤더는 업무 코드 전에 거절한다.
 */
class FinanceTrustedContextBoundaryHardeningTests {

    @Test
    fun abnormalPathsAreRejectedBeforeTheChainEvenWithAValidEnvelope() {
        val filter = FinanceTrustedContextFilter(publicFixtureSecret())
        listOf(
            "/finance%2Fjournals",
            "/%66inance/journals",
            "//finance/journals",
            "/finance/journals;jsessionid=x",
            "/finance/journals/../journals",
            "/finance/./journals",
            "/finance/journals%3Bx",
        ).forEach { uri ->
            val response = MockHttpServletResponse()
            var chainCalled = false
            filter.doFilter(request("GET", uri, validHeaders()), response, chain { chainCalled = true })
            assertThat(response.status).describedAs(uri).isEqualTo(403)
            assertThat(chainCalled).describedAs(uri).isFalse()
        }
    }

    @Test
    fun unknownNonPublicPathsFailClosedWithoutEnvelopeOrWithEnvelope() {
        val filter = FinanceTrustedContextFilter(publicFixtureSecret())
        listOf(
            request("GET", "/no-such-route", emptyMap()),
            request("GET", "/no-such-route", validHeaders()),
            request("GET", "/actuator/health", emptyMap()),
        ).forEach { request ->
            val response = MockHttpServletResponse()
            var chainCalled = false
            filter.doFilter(request, response, chain { chainCalled = true })
            assertThat(response.status).describedAs(request.requestURI).isEqualTo(403)
            assertThat(chainCalled).describedAs(request.requestURI).isFalse()
        }
    }

    @Test
    fun errorPathIsTheOnlyPublicPathAndPassesThroughUnchanged() {
        // 공개 경로는 /error 하나다(Spring Boot 기본 오류 처리). 업무 데이터를 주지 않는다.
        val filter = FinanceTrustedContextFilter(publicFixtureSecret())
        val response = MockHttpServletResponse()
        var chainCalled = false
        filter.doFilter(request("GET", "/error", emptyMap()), response, chain { chainCalled = true })
        assertThat(chainCalled).isTrue()
        assertThat(response.status).isEqualTo(200)
    }

    @Test
    fun identityHeaderRepeatedWithDifferentCaseIsRejectedBeforeTheChain() {
        val filter = FinanceTrustedContextFilter(publicFixtureSecret())
        val subject = encodedSubject("owner-a")
        val request = request("GET", "/finance/journals", validHeaders())
        request.addHeader("x-finance-subject", subject)
        val response = MockHttpServletResponse()
        var chainCalled = false
        filter.doFilter(request, response, chain { chainCalled = true })
        assertThat(response.status).isEqualTo(403)
        assertThat(chainCalled).isFalse()
    }

    @Test
    fun trustedModeFailsStartupWhenTheSecretIsMissingOrTooShort() {
        val runner = ApplicationContextRunner()
            .withUserConfiguration(FinanceTrustedContextConfiguration::class.java)
        val base = arrayOf(
            "spring.profiles.active=finance-trusted-context-reference",
            "finance.auth.mode=trusted-context",
        )
        listOf(
            "finance.auth.trusted-context.service-secret=",
            "finance.auth.trusted-context.service-secret=" + "a".repeat(31),
        ).forEach { secretLine ->
            runner.withPropertyValues(*base, secretLine).run { context ->
                assertThat(context).describedAs("secret line length check").hasFailed()
            }
        }
        // 대조군: 길이 32의 출력 가능한 값이면 기동한다.
        runner.withPropertyValues(*base, "finance.auth.trusted-context.service-secret=" + "a".repeat(32))
            .run { context -> assertThat(context).hasNotFailed() }
    }

    private fun request(method: String, uri: String, headers: Map<String, String>): MockHttpServletRequest {
        val request = MockHttpServletRequest(method, uri)
        headers.forEach { (name, value) -> request.addHeader(name, value) }
        return request
    }

    private fun chain(onCall: () -> Unit): FilterChain = FilterChain { _: ServletRequest, _: ServletResponse -> onCall() }

    private fun validHeaders(): Map<String, String> = mapOf(
        FinanceTrustedContextFilter.HEADER_VERSION to FinanceTrustedContextFilter.CONTEXT_VERSION,
        FinanceTrustedContextFilter.HEADER_SERVICE_ID to FinanceTrustedContextFilter.SERVICE_ID,
        FinanceTrustedContextFilter.HEADER_SECRET to publicFixtureSecret(),
        FinanceTrustedContextFilter.HEADER_AUDIENCE to FinanceTrustedContextFilter.AUDIENCE,
        FinanceTrustedContextFilter.HEADER_SUBJECT to encodedSubject("owner-a"),
    )

    private fun encodedSubject(subject: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(subject.toByteArray(StandardCharsets.UTF_8))

    private fun publicFixtureSecret(): String = Properties().run {
        this@FinanceTrustedContextBoundaryHardeningTests.javaClass.classLoader
            .getResourceAsStream("application-finance-trusted-context-reference.properties")
            .use { stream -> load(requireNotNull(stream)) }
        getProperty("finance.auth.trusted-context.service-secret")
    }
}
