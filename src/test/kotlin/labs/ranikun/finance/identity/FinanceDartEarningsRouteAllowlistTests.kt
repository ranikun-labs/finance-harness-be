package labs.ranikun.finance.identity

import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.identity.web.FinanceTrustedContextFilter
import labs.ranikun.finance.identity.web.FinanceTrustedContextRequestAttributes
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Properties

/**
 * DART 실적 분석 경로(POST /finance/dart-earnings/analysis) 허용 범위 고정.
 * 정확한 경로 + POST 하나만 통과해야 한다. 접두사·와일드카드·대소문자 완화는 회귀로 본다.
 */
class FinanceDartEarningsRouteAllowlistTests {

    @Test
    fun exactPostWithValidEnvelopeReachesChainWithImmutableIdentity() {
        val filter = FinanceTrustedContextFilter(publicFixtureSecret())
        val request = request("POST", ANALYSIS_PATH, "owner-a")
        val response = MockHttpServletResponse()
        var chainCalled = false
        var identity: Any? = null

        filter.doFilter(request, response, FilterChain { req: ServletRequest, _: ServletResponse ->
            chainCalled = true
            identity = req.getAttribute(FinanceTrustedContextRequestAttributes.IDENTITY_USER_ID)
        })

        assertThat(chainCalled).isTrue()
        assertThat(identity).isEqualTo(IdentityUserId("owner-a"))
        assertThat(request.getAttribute(FinanceTrustedContextRequestAttributes.IDENTITY_USER_ID)).isNull()
    }

    @Test
    fun exactPathWithOtherMethodsIsForbiddenBeforeChain() {
        assertForbiddenWithEnvelope(
            listOf("GET", "PUT", "PATCH", "DELETE", "HEAD").map { it to ANALYSIS_PATH },
        )
    }

    @Test
    fun nearbyPathsAreForbiddenBeforeChainEvenWithPost() {
        assertForbiddenWithEnvelope(
            listOf(
                "$ANALYSIS_PATH/x",
                "$ANALYSIS_PATH/",
                "$ANALYSIS_PATH.json",
                "$ANALYSIS_PATH;jsessionid=x",
                "/finance/dart-earnings",
                "/finance/dart-earnings/",
                "/finance/dart-earnings/ANALYSIS",
                "/finance/dart-earnings/Analysis",
                "/finance/Dart-Earnings/analysis",
            ).map { "POST" to it },
        )
    }

    @Test
    fun exactPathWithoutEnvelopeIsForbiddenBeforeChain() {
        val filter = FinanceTrustedContextFilter(publicFixtureSecret())
        val request = MockHttpServletRequest("POST", ANALYSIS_PATH)
        val response = MockHttpServletResponse()
        var chainCalled = false

        filter.doFilter(request, response, FilterChain { _: ServletRequest, _: ServletResponse -> chainCalled = true })

        assertThat(response.status).isEqualTo(403)
        assertThat(chainCalled).isFalse()
    }

    private fun assertForbiddenWithEnvelope(cases: List<Pair<String, String>>) {
        val filter = FinanceTrustedContextFilter(publicFixtureSecret())
        cases.forEach { (method, path) ->
            val request = request(method, path, "owner-a")
            val response = MockHttpServletResponse()
            var chainCalled = false

            filter.doFilter(request, response, FilterChain { _: ServletRequest, _: ServletResponse -> chainCalled = true })

            assertThat(response.status).describedAs("$method $path").isEqualTo(403)
            assertThat(chainCalled).describedAs("$method $path").isFalse()
        }
    }

    private fun request(method: String, path: String, subject: String): MockHttpServletRequest {
        val request = MockHttpServletRequest(method, path)
        headers(subject).forEach { (name, value) -> request.addHeader(name, value) }
        return request
    }

    private fun headers(subject: String): Map<String, String> = mapOf(
        FinanceTrustedContextFilter.HEADER_VERSION to FinanceTrustedContextFilter.CONTEXT_VERSION,
        FinanceTrustedContextFilter.HEADER_SERVICE_ID to FinanceTrustedContextFilter.SERVICE_ID,
        FinanceTrustedContextFilter.HEADER_SECRET to publicFixtureSecret(),
        FinanceTrustedContextFilter.HEADER_AUDIENCE to FinanceTrustedContextFilter.AUDIENCE,
        FinanceTrustedContextFilter.HEADER_SUBJECT to Base64.getUrlEncoder().withoutPadding()
            .encodeToString(subject.toByteArray(StandardCharsets.UTF_8)),
    )

    private fun publicFixtureSecret(): String = Properties().run {
        this@FinanceDartEarningsRouteAllowlistTests.javaClass.classLoader
            .getResourceAsStream("application-finance-trusted-context-reference.properties")
            .use { stream -> load(requireNotNull(stream)) }
        getProperty("finance.auth.trusted-context.service-secret")
    }

    private companion object {
        const val ANALYSIS_PATH = "/finance/dart-earnings/analysis"
    }
}
