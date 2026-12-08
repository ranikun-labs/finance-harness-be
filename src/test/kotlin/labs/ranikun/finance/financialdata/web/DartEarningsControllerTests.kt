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
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/**
 * 계약 확인: 엔드포인트·응답 필드·상태값. 실제 DART·모델 호출 없음(fixture gateway, 가짜 해석 모델).
 */
class DartEarningsControllerTests {

    private val currentUser = object : CurrentUserPort {
        override fun currentUserId() = IdentityUserId("test-user")
    }

    private fun mvc(configured: Boolean, gateway: CountingDartGateway): MockMvc =
        MockMvcBuilders.standaloneSetup(DartEarningsController(guard(configured, gateway), currentUser)).build()

    private fun guard(configured: Boolean, gateway: CountingDartGateway): DartEarningsQueryGuard {
        val service = DartEarningsQueryService(
            DartEarningsFixtures.tool(gateway),
            configured,
            DeterministicEarningsInterpretationAdapter(),
        )
        val clock = Clock.fixed(Instant.parse("2026-12-07T00:00:00Z"), ZoneOffset.UTC)
        return DartEarningsQueryGuard(
            service = service,
            dataSourceConfigured = configured,
            cache = DartEarningsResultCache(Duration.ofHours(24), 500, clock),
            limiter = DartEarningsRateLimiter(perMinute = 5, perDay = 30, clock = clock),
        )
    }

    @Test
    fun `분당 6번째 요청은 429 RATE_LIMITED와 Retry-After를 돌려주고 DART를 더 부르지 않는다`() {
        val gateway = CountingDartGateway(emptyMap())
        val mvc = mvc(configured = true, gateway = gateway)
        // 연도를 바꿔 캐시가 끼어들지 않게 한다(NO_DATA는 캐시하지 않으므로 매번 DART를 부른다).
        for (year in 2015..2019) {
            mvc.perform(post("/finance/dart-earnings/analysis").contentType(MediaType.APPLICATION_JSON)
                .content("""{"stockCode":"900001","bsnsYear":$year,"period":"Q3"}"""))
                .andExpect(status().isOk)
        }
        val callsBefore = gateway.calls
        mvc.perform(post("/finance/dart-earnings/analysis").contentType(MediaType.APPLICATION_JSON)
            .content("""{"stockCode":"900001","bsnsYear":2020,"period":"Q3"}"""))
            .andExpect(status().isTooManyRequests)
            .andExpect(header().exists("Retry-After"))
            .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
        org.junit.jupiter.api.Assertions.assertEquals(callsBefore, gateway.calls)
    }

    private val validBody = """{"stockCode":"900001","bsnsYear":2025,"period":"Q3","basis":"CONSOLIDATED"}"""

    @Test
    fun `정상 요청은 계약 필드와 면책 고지를 포함해 200으로 응답한다`() {
        val gateway = CountingDartGateway(DartEarningsFixtures.okReplies())
        mvc(configured = true, gateway = gateway)
            .perform(post("/finance/dart-earnings/analysis").contentType(MediaType.APPLICATION_JSON).content(validBody))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("OK"))
            .andExpect(jsonPath("$.disclaimer").value(org.hamcrest.Matchers.containsString("투자 권유가 아니며")))
            .andExpect(jsonPath("$.request.stockCode").value("900001"))
            .andExpect(jsonPath("$.request.period").value("Q3"))
            .andExpect(jsonPath("$.currency").value("KRW"))
            .andExpect(jsonPath("$.disclosureStatus").value("CONFIRMED"))
            .andExpect(jsonPath("$.current.revenueKrw").value(1100000))
            .andExpect(jsonPath("$.current.operatingProfitKrw").value(110000))
            .andExpect(jsonPath("$.current.rceptNo").value(DartEarningsFixtures.RCEPT_NO))
            .andExpect(jsonPath("$.metrics.operatingMarginPct").value(10.00))
            .andExpect(jsonPath("$.interpretation.status").value("GENERATED"))
            .andExpect(jsonPath("$.interpretation.text").value(org.hamcrest.Matchers.containsString("1,100,000원")))
            // RPL-368 MINOR-4: 응답 JSON에서 문장 구분이 나가는지 확인한다. 첫 문장은 사실(FACT)이다.
            .andExpect(jsonPath("$.interpretation.sections[0].kind").value("FACT"))
    }

    @Test
    fun `직전 분기 한도 초과면 최상위 OK를 유지하고 전년 동기를 SKIPPED_LIMIT_EXCEEDED로 알린다`() {
        // 계약 v2 8.1: priorYear=null이 "해당 없음"이 아니라 "조회 건너뜀"임을 comparisons로 구분한다.
        // validBody는 2025 Q3다. 직전 분기는 2025 H1(11012)이므로 그 조회를 한도 초과로 만든다.
        val replies = DartEarningsFixtures.okReplies() +
            mapOf("2025|11012" to labs.ranikun.finance.financialdata.domain.DartStatementsResult.Failed(
                labs.ranikun.finance.financialdata.domain.DartToolStatus.LIMIT_EXCEEDED,
            ))
        mvc(configured = true, gateway = CountingDartGateway(replies))
            .perform(post("/finance/dart-earnings/analysis").contentType(MediaType.APPLICATION_JSON).content(validBody))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("OK"))
            .andExpect(jsonPath("$.priorYear").doesNotExist())
            .andExpect(jsonPath("$.comparisons.previousQuarter").value("FAILED"))
            .andExpect(jsonPath("$.comparisons.priorYear").value("SKIPPED_LIMIT_EXCEEDED"))
    }

    @Test
    fun `데이터 소스 미설정이면 comparisons는 null이다`() {
        val gateway = CountingDartGateway(DartEarningsFixtures.okReplies())
        mvc(configured = false, gateway = gateway)
            .perform(post("/finance/dart-earnings/analysis").contentType(MediaType.APPLICATION_JSON).content(validBody))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.comparisons").doesNotExist())
    }

    @Test
    fun `데이터 소스 미설정이면 가짜 수치 없이 명확한 상태를 돌려준다`() {
        val gateway = CountingDartGateway(DartEarningsFixtures.okReplies())
        mvc(configured = false, gateway = gateway)
            .perform(post("/finance/dart-earnings/analysis").contentType(MediaType.APPLICATION_JSON).content(validBody))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("DATA_SOURCE_NOT_CONFIGURED"))
            .andExpect(jsonPath("$.interpretation.status").value("SKIPPED"))
            .andExpect(jsonPath("$.interpretation.text").doesNotExist())
            // RPL-368 MINOR-4: 생략 상태에서는 문장 목록이 비어 있어야 한다(계약 2.1절 상태별 채움).
            .andExpect(jsonPath("$.interpretation.sections").isEmpty())
            .andExpect(jsonPath("$.disclaimer").exists())
    }

    @Test
    fun `잘못된 종목코드는 400과 INVALID_REQUEST를 돌려주고 DART를 호출하지 않는다`() {
        val gateway = CountingDartGateway(DartEarningsFixtures.okReplies())
        mvc(configured = true, gateway = gateway)
            .perform(
                post("/finance/dart-earnings/analysis").contentType(MediaType.APPLICATION_JSON)
                    .content("""{"stockCode":"12345","bsnsYear":2025,"period":"Q3"}"""),
            )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
            .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("12345"))))
        org.junit.jupiter.api.Assertions.assertEquals(0, gateway.calls)
    }

    @Test
    fun `알 수 없는 기간 값은 400으로 거부한다`() {
        val gateway = CountingDartGateway(DartEarningsFixtures.okReplies())
        mvc(configured = true, gateway = gateway)
            .perform(
                post("/finance/dart-earnings/analysis").contentType(MediaType.APPLICATION_JSON)
                    .content("""{"stockCode":"900001","bsnsYear":2025,"period":"Q4"}"""),
            )
            .andExpect(status().isBadRequest)
    }
}
