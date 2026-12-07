package labs.ranikun.finance.financialdata

import labs.ranikun.finance.financialdata.adapter.DeterministicEarningsInterpretationAdapter
import labs.ranikun.finance.financialdata.application.DartEarningsQueryService
import labs.ranikun.finance.financialdata.application.EarningsFacts
import labs.ranikun.finance.financialdata.application.EarningsInterpretationGuard
import labs.ranikun.finance.financialdata.application.EarningsInterpretationPort
import labs.ranikun.finance.financialdata.application.EarningsInterpretationStatus
import labs.ranikun.finance.financialdata.application.EarningsQueryStatus
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.DartStatementsResult
import labs.ranikun.finance.financialdata.domain.DartToolStatus
import labs.ranikun.finance.financialdata.domain.FsBasis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class DartEarningsQueryServiceTests {

    private fun service(
        gateway: CountingDartGateway,
        configured: Boolean = true,
        interpreter: EarningsInterpretationPort = DeterministicEarningsInterpretationAdapter(),
    ) = DartEarningsQueryService(DartEarningsFixtures.tool(gateway), configured, interpreter)

    private fun query(service: DartEarningsQueryService) =
        service.query(DartEarningsFixtures.STOCK_CODE, 2025, DartReportPeriod.Q3, FsBasis.CONSOLIDATED)

    @Test
    fun `키가 없으면 DART를 호출하지 않고 데이터 소스 미설정 상태를 돌려준다`() {
        val gateway = CountingDartGateway(DartEarningsFixtures.okReplies())
        val result = query(service(gateway, configured = false))

        assertEquals(EarningsQueryStatus.DATA_SOURCE_NOT_CONFIGURED, result.status)
        assertNull(result.analysis)
        assertEquals(EarningsInterpretationStatus.SKIPPED, result.interpretation.status)
        assertNull(result.interpretation.text)
        assertEquals(0, gateway.calls)
    }

    @Test
    fun `정상 fixture는 코드가 계산한 수치와 검증을 통과한 해석을 함께 돌려준다`() {
        val gateway = CountingDartGateway(DartEarningsFixtures.okReplies())
        val result = query(service(gateway))

        assertEquals(EarningsQueryStatus.OK, result.status)
        val analysis = result.analysis!!
        assertEquals(BigDecimal("10.00"), analysis.operatingMarginPct)
        assertEquals(BigDecimal("10.00"), analysis.revenueQoqPct)
        assertEquals(BigDecimal("37.50"), analysis.operatingProfitYoyPct)
        assertEquals(EarningsInterpretationStatus.GENERATED, result.interpretation.status)
        val text = result.interpretation.text!!
        assertTrue(text.contains("1,100,000원"), text)
        assertTrue(text.contains("37.50%"), text)
        assertTrue(text.contains(DartEarningsFixtures.RCEPT_NO), text)
        // 조회 대상: 현재 분기 + 직전 분기(H1) + 전년 동기 = 3회
        assertEquals(3, gateway.calls)
    }

    @Test
    fun `해석 문장에 입력에 없는 숫자가 있으면 문장을 버리고 수치는 그대로 준다`() {
        val fabricating = EarningsInterpretationPort { "2025년 3분기 매출액은 999,999원입니다." }
        val result = query(service(CountingDartGateway(DartEarningsFixtures.okReplies()), interpreter = fabricating))

        assertEquals(EarningsQueryStatus.OK, result.status)
        assertEquals(EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH, result.interpretation.status)
        assertNull(result.interpretation.text)
        assertEquals(BigDecimal("10.00"), result.analysis!!.operatingMarginPct)
    }

    @Test
    fun `매수 권유 표현이 있으면 정책 위반으로 문장을 버린다`() {
        val advising = EarningsInterpretationPort { "영업이익이 좋아 매수를 추천합니다. 매출액은 1,100,000원입니다." }
        val result = query(service(CountingDartGateway(DartEarningsFixtures.okReplies()), interpreter = advising))

        assertEquals(EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION, result.interpretation.status)
        assertNull(result.interpretation.text)
    }

    @Test
    fun `모델 예외나 빈 응답은 UNAVAILABLE이고 수치 응답은 유지된다`() {
        val throwing = EarningsInterpretationPort { error("upstream key=SECRET-XYZ") }
        val thrown = query(service(CountingDartGateway(DartEarningsFixtures.okReplies()), interpreter = throwing))
        assertEquals(EarningsInterpretationStatus.UNAVAILABLE, thrown.interpretation.status)
        assertNull(thrown.interpretation.text)
        assertEquals(EarningsQueryStatus.OK, thrown.status)

        val empty = EarningsInterpretationPort { "  " }
        val blank = query(service(CountingDartGateway(DartEarningsFixtures.okReplies()), interpreter = empty))
        assertEquals(EarningsInterpretationStatus.UNAVAILABLE, blank.interpretation.status)
    }

    @Test
    fun `영업이익이 없는 부분 결과는 PARTIAL이고 해석하지 않는다`() {
        val replies = DartEarningsFixtures.okReplies() + mapOf(
            "2025|11014" to DartEarningsFixtures.ok(revenue = "1,100,000", operatingProfit = null),
        )
        var called = false
        val spy = EarningsInterpretationPort { called = true; "unused" }
        val result = query(service(CountingDartGateway(replies), interpreter = spy))

        assertEquals(EarningsQueryStatus.PARTIAL, result.status)
        assertEquals(EarningsInterpretationStatus.SKIPPED, result.interpretation.status)
        assertTrue(!called, "PARTIAL 결과는 모델을 호출하지 않는다")
    }

    @Test
    fun `DART 한도 초과는 LIMIT_EXCEEDED로 매핑되고 값을 만들지 않는다`() {
        val replies = mapOf("2025|11014" to DartStatementsResult.Failed(DartToolStatus.LIMIT_EXCEEDED))
        val result = query(service(CountingDartGateway(replies)))

        assertEquals(EarningsQueryStatus.LIMIT_EXCEEDED, result.status)
        assertNull(result.analysis!!.current.revenueKrw)
        assertEquals(EarningsInterpretationStatus.SKIPPED, result.interpretation.status)
    }

    @Test
    fun `가드는 입력 수치 표기와 다른 표기(10 대 10 00)를 불일치로 본다`() {
        val facts = EarningsFacts(
            stockCode = DartEarningsFixtures.STOCK_CODE,
            bsnsYear = 2025,
            period = DartReportPeriod.Q3,
            basis = FsBasis.CONSOLIDATED,
            revenueKrw = 1_100_000L,
            operatingProfitKrw = 110_000L,
            operatingMarginPct = BigDecimal("10.00"),
            revenueQoqPct = null,
            operatingProfitQoqPct = null,
            revenueYoyPct = null,
            operatingProfitYoyPct = null,
            receiptNo = null,
            originalUrl = null,
        )
        assertEquals(
            EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH,
            EarningsInterpretationGuard.verdict("영업이익률은 10.0%입니다.", facts),
        )
        assertEquals(
            EarningsInterpretationStatus.GENERATED,
            EarningsInterpretationGuard.verdict("영업이익률은 10.00%입니다.", facts),
        )
    }
}
