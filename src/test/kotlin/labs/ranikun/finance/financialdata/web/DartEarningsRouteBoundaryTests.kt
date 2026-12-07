package labs.ranikun.finance.financialdata.web

import labs.ranikun.finance.financialdata.CountingDartGateway
import labs.ranikun.finance.financialdata.DartEarningsFixtures
import labs.ranikun.finance.financialdata.adapter.DeterministicEarningsInterpretationAdapter
import labs.ranikun.finance.financialdata.application.DartEarningsQueryGuard
import labs.ranikun.finance.financialdata.application.DartEarningsQueryService
import labs.ranikun.finance.financialdata.application.DartEarningsRateLimiter
import labs.ranikun.finance.financialdata.application.DartEarningsResultCache
import labs.ranikun.finance.identity.application.CurrentUserPort
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.identity.web.FinanceTrustedContextFilter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.Properties

/**
 * dev 경로 경계(RPL-331 F2): 신뢰 컨텍스트 필터가 통과시키는 것은 정확한 경로 POST뿐이다.
 * 대소문자 변형·servletPath 변형은 2xx가 되면 안 되고, DART 컨트롤러에도 닿지 않아야 한다(호출 수 0).
 * 정상 경로 대조군으로 같은 envelope에서 200을 확인해 음성 결과가 헤더 문제가 아님을 보인다.
 */
class DartEarningsRouteBoundaryTests {

    private val gateway = CountingDartGateway(DartEarningsFixtures.okReplies())
    private val currentUser = object : CurrentUserPort {
        override fun currentUserId() = IdentityUserId("owner-a")
    }

    private val mvc: MockMvc = run {
        val service = DartEarningsQueryService(
            DartEarningsFixtures.tool(gateway),
            true,
            DeterministicEarningsInterpretationAdapter(),
        )
        val clock = Clock.systemUTC()
        val guard = DartEarningsQueryGuard(
            service = service,
            dataSourceConfigured = true,
            cache = DartEarningsResultCache(Duration.ofHours(24), 500, clock),
            limiter = DartEarningsRateLimiter(5, 30, clock),
        )
        MockMvcBuilders.standaloneSetup(DartEarningsController(guard, currentUser))
            .addFilters<StandaloneMockMvcBuilder>(FinanceTrustedContextFilter(publicFixtureSecret()))
            .build()
    }

    private val body = """{"stockCode":"900001","bsnsYear":2025,"period":"Q3","basis":"CONSOLIDATED"}"""

    @Test
    fun `정확한 경로와 envelope이면 200이다(대조군)`() {
        mvc.perform(withEnvelope(post(ANALYSIS_PATH)))
            .andExpect(status().isOk)
    }

    @Test
    fun `대문자 경로는 2xx가 아니고 DART를 호출하지 않는다`() {
        val before = gateway.calls
        val result = mvc.perform(withEnvelope(post("/FINANCE/dart-earnings/analysis"))).andReturn()
        assertNotSuccessful(result.response.status)
        assertEquals(before, gateway.calls)
    }

    @Test
    fun `servletPath를 다르게 둔 변형은 2xx가 아니고 DART를 호출하지 않는다`() {
        val before = gateway.calls
        val result = mvc.perform(withEnvelope(post(ANALYSIS_PATH).servletPath("/finance"))).andReturn()
        assertNotSuccessful(result.response.status)
        assertEquals(before, gateway.calls)
    }

    @Test
    fun `servletPath를 경로 전체로 둔 변형도 필터 기준(요청 경로 일치)에서 2xx가 아니다`() {
        val before = gateway.calls
        val result = mvc.perform(withEnvelope(post("/finance/dart-earnings/ANALYSIS").servletPath("/finance/dart-earnings/ANALYSIS")))
            .andReturn()
        assertNotSuccessful(result.response.status)
        assertEquals(before, gateway.calls)
    }

    private fun withEnvelope(builder: MockHttpServletRequestBuilder): MockHttpServletRequestBuilder {
        headers().forEach { (name, value) -> builder.header(name, value) }
        return builder.contentType(MediaType.APPLICATION_JSON).content(body)
    }

    private fun assertNotSuccessful(code: Int) {
        assertFalse(code in 200..299, "2xx가 나오면 안 된다: $code")
    }

    private fun headers(): Map<String, String> = mapOf(
        FinanceTrustedContextFilter.HEADER_VERSION to FinanceTrustedContextFilter.CONTEXT_VERSION,
        FinanceTrustedContextFilter.HEADER_SERVICE_ID to FinanceTrustedContextFilter.SERVICE_ID,
        FinanceTrustedContextFilter.HEADER_SECRET to publicFixtureSecret(),
        FinanceTrustedContextFilter.HEADER_AUDIENCE to FinanceTrustedContextFilter.AUDIENCE,
        FinanceTrustedContextFilter.HEADER_SUBJECT to Base64.getUrlEncoder().withoutPadding()
            .encodeToString("owner-a".toByteArray(StandardCharsets.UTF_8)),
    )

    private fun publicFixtureSecret(): String = Properties().run {
        this@DartEarningsRouteBoundaryTests.javaClass.classLoader
            .getResourceAsStream("application-finance-trusted-context-reference.properties")
            .use { stream -> load(requireNotNull(stream)) }
        getProperty("finance.auth.trusted-context.service-secret")
    }

    private companion object {
        const val ANALYSIS_PATH = "/finance/dart-earnings/analysis"
    }
}
