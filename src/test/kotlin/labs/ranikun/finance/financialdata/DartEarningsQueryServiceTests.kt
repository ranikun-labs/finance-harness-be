package labs.ranikun.finance.financialdata

import labs.ranikun.finance.financialdata.adapter.DeterministicEarningsInterpretationAdapter
import labs.ranikun.finance.financialdata.application.DartEarningsQueryService
import labs.ranikun.finance.financialdata.application.EarningsFacts
import labs.ranikun.finance.financialdata.application.EarningsInterpretation
import labs.ranikun.finance.financialdata.application.EarningsInterpretationPort
import labs.ranikun.finance.financialdata.application.InterpretationKind
import labs.ranikun.finance.financialdata.application.EarningsInterpretationStatus
import labs.ranikun.finance.financialdata.application.EarningsQueryStatus
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.DartStatementsResult
import labs.ranikun.finance.financialdata.domain.DartToolStatus
import labs.ranikun.finance.financialdata.domain.FsBasis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
    fun `정상 fixture는 코드가 계산한 수치와 틀로 만든 해석을 함께 돌려준다`() {
        val gateway = CountingDartGateway(DartEarningsFixtures.okReplies())
        val result = query(service(gateway))

        assertEquals(EarningsQueryStatus.OK, result.status)
        val analysis = result.analysis!!
        assertEquals(BigDecimal("10.00"), analysis.operatingMarginPct)
        assertEquals(BigDecimal("10.00"), analysis.revenueQoqPct)
        assertEquals(BigDecimal("37.50"), analysis.operatingProfitYoyPct)
        assertEquals(EarningsInterpretationStatus.GENERATED, result.interpretation.status)
        val text = result.interpretation.text!!
        assertTrue(text.startsWith("2025년 3분기(3개월) 기준입니다. "), text)
        assertTrue(text.contains("매출액은 1,100,000원입니다."), text)
        assertTrue(text.contains("전년 동기 대비 영업이익은 37.50% 증가했습니다."), text)
        assertTrue(text.contains(DartEarningsFixtures.RCEPT_NO), text)
        // 조회 대상: 현재 분기 + 직전 분기(H1) + 전년 동기 = 3회
        assertEquals(3, gateway.calls)
    }

    @Test
    fun `적자 기준값의 영업이익 증감은 증감률 문장 대신 적자 상태 문장으로 쓰고 metrics 값은 그대로 둔다`() {
        // 기준 -100 → 이번 -50: 계산값은 +50%지만 적자 축소를 "증가"로 읽히게 하지 않는다. 적자 상태 문장만 쓴다.
        val replies = DartEarningsFixtures.okReplies() + mapOf(
            "2025|11014" to DartEarningsFixtures.ok(revenue = "1,100,000", operatingProfit = "-50"),
            "2025|11012" to DartEarningsFixtures.ok(revenue = "1,000,000", operatingProfit = "-100"),
        )
        val result = query(service(CountingDartGateway(replies)))

        val text = result.interpretation.text!!
        assertTrue(text.contains("직전 분기 대비 영업이익은 적자가 이어졌습니다."), text)
        assertTrue(text.contains("전년 동기 대비 영업이익은 흑자에서 적자로 전환했습니다."), text)
        assertFalse(text.contains("50.00%"), text)
        assertTrue(text.contains("직전 분기 대비 매출액은 10.00% 증가했습니다."), text)
        assertEquals(BigDecimal("50.00"), result.analysis!!.operatingProfitQoqPct)
    }

    @Test
    fun `적자에서 흑자로 바뀐 영업이익은 전환 문장으로 쓰고 기준이 양수인 전년 비교는 증감률로 유지한다`() {
        // 기준 -100 → 이번 +100: 전분기 대비는 흑자 전환 문장. 전년 동기는 기준·이번 값이 모두 양수라 증감률 문장.
        val replies = DartEarningsFixtures.okReplies() + mapOf(
            "2025|11014" to DartEarningsFixtures.ok(revenue = "1,100,000", operatingProfit = "100"),
            "2025|11012" to DartEarningsFixtures.ok(revenue = "1,000,000", operatingProfit = "-100"),
        )
        val result = query(service(CountingDartGateway(replies)))

        val text = result.interpretation.text!!
        assertTrue(text.contains("직전 분기 대비 영업이익은 적자에서 흑자로 전환했습니다."), text)
        // 전환 판정이 우선이라 같은 기준의 "모두 증가" 문장은 나오지 않는다(계약 2.2절 첫 일치 규칙).
        assertFalse(text.contains("직전 분기 대비 매출액과 영업이익이 모두 증가했습니다."), text)
        assertTrue(text.contains("전년 동기 대비 영업이익은 99.88% 감소했습니다."), text)
    }

    @Test
    fun `영업이익이 양수에서 0원이 되면 100퍼센트 감소로 쓰고 전환 문장은 만들지 않는다`() {
        // RPL-327 F2 / P3 (실제 조회 경로): 직전 분기 100,000 → 이번 0. 증감률 -100.00%는 감소 문장으로 나간다.
        val replies = DartEarningsFixtures.okReplies() + mapOf(
            "2025|11014" to DartEarningsFixtures.ok(revenue = "1,100,000", operatingProfit = "0"),
        )
        val result = query(service(CountingDartGateway(replies)))

        val text = result.interpretation.text!!
        assertTrue(text.contains("직전 분기 대비 영업이익은 100.00% 감소했습니다."), text)
        assertTrue(text.contains("전년 동기 대비 영업이익은 100.00% 감소했습니다."), text)
        assertFalse(text.contains("적자"), text)
        assertFalse(text.contains("흑자"), text)
    }

    @Test
    fun `모델이 허용 목록 밖의 자유 문장을 내면 버리고 수치는 그대로 준다`() {
        val freeText = EarningsInterpretationPort { listOf("2025년 3분기 매출액은 999,999원입니다.") }
        val result = query(service(CountingDartGateway(DartEarningsFixtures.okReplies()), interpreter = freeText))

        assertEquals(EarningsQueryStatus.OK, result.status)
        assertEquals(EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION, result.interpretation.status)
        assertNull(result.interpretation.text)
        assertEquals(BigDecimal("10.00"), result.analysis!!.operatingMarginPct)
    }

    @Test
    fun `권유 문장도 틀 ID가 아니므로 정책 위반으로 버린다`() {
        val advising = EarningsInterpretationPort { listOf("매수를 추천합니다.") }
        val result = query(service(CountingDartGateway(DartEarningsFixtures.okReplies()), interpreter = advising))

        assertEquals(EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION, result.interpretation.status)
        assertNull(result.interpretation.text)
    }

    @Test
    fun `모델 예외는 UNAVAILABLE이고 예외 메시지를 응답에 싣지 않는다`() {
        val throwing = EarningsInterpretationPort { error("upstream key=SECRET-XYZ") }
        val thrown = query(service(CountingDartGateway(DartEarningsFixtures.okReplies()), interpreter = throwing))

        assertEquals(EarningsInterpretationStatus.UNAVAILABLE, thrown.interpretation.status)
        assertNull(thrown.interpretation.text)
        assertEquals(EarningsQueryStatus.OK, thrown.status)
    }

    @Test
    fun `문장 조립기가 예외를 던지면 해석만 UNAVAILABLE이고 수치와 analysis는 정상 경로와 같다`() {
        // RPL-368 MINOR-3: 조립기 예외 경로를 직접 검증한다. 정상 경로의 수치와 비교해 수치가 그대로인지 본다.
        val baseline = query(service(CountingDartGateway(DartEarningsFixtures.okReplies())))
        val throwingComposer: (List<String>?, EarningsFacts) -> EarningsInterpretation = { _, _ ->
            throw IllegalStateException("조립기 내부 예외")
        }
        val tool = DartEarningsFixtures.tool(CountingDartGateway(DartEarningsFixtures.okReplies()))
        val thrown = DartEarningsQueryService(
            tool,
            true,
            DeterministicEarningsInterpretationAdapter(),
            throwingComposer,
        ).let { query(it) }

        assertEquals(EarningsInterpretationStatus.UNAVAILABLE, thrown.interpretation.status)
        assertTrue(thrown.interpretation.sections.isEmpty())
        assertNull(thrown.interpretation.text)
        assertEquals(EarningsQueryStatus.OK, thrown.status)
        val analysis = thrown.analysis!!
        val expected = baseline.analysis!!
        assertEquals(expected.current.revenueKrw, analysis.current.revenueKrw)
        assertEquals(expected.current.operatingProfitKrw, analysis.current.operatingProfitKrw)
        assertEquals(expected.operatingMarginPct, analysis.operatingMarginPct)
        assertEquals(expected.revenueQoqPct, analysis.revenueQoqPct)
        assertEquals(expected.operatingProfitYoyPct, analysis.operatingProfitYoyPct)
        assertEquals(expected.comparisons, analysis.comparisons)
    }

    @Test
    fun `응답 없음(null)은 UNAVAILABLE이고 빈 목록은 허용 목록 밖이라 버린다`() {
        val none = EarningsInterpretationPort { null }
        val nullResult = query(service(CountingDartGateway(DartEarningsFixtures.okReplies()), interpreter = none))
        assertEquals(EarningsInterpretationStatus.UNAVAILABLE, nullResult.interpretation.status)

        val empty = EarningsInterpretationPort { emptyList() }
        val emptyResult = query(service(CountingDartGateway(DartEarningsFixtures.okReplies()), interpreter = empty))
        assertEquals(EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION, emptyResult.interpretation.status)
    }

    @Test
    fun `영업이익이 없는 부분 결과는 PARTIAL이고 해석 모델을 호출하지 않는다`() {
        val replies = DartEarningsFixtures.okReplies() + mapOf(
            "2025|11014" to DartEarningsFixtures.ok(revenue = "1,100,000", operatingProfit = null),
        )
        var called = false
        val spy = EarningsInterpretationPort { called = true; listOf("REVENUE_AMOUNT") }
        val result = query(service(CountingDartGateway(replies), interpreter = spy))

        assertEquals(EarningsQueryStatus.PARTIAL, result.status)
        assertEquals(EarningsInterpretationStatus.SKIPPED, result.interpretation.status)
        assertFalse(called, "PARTIAL 결과는 모델을 호출하지 않는다")
    }

    @Test
    fun `정상 fixture의 해석 sections는 사실 문장, 판정 문장 순서이고 text는 sections를 공백으로 이은 값이다`() {
        val result = query(service(CountingDartGateway(DartEarningsFixtures.okReplies())))

        val sections = result.interpretation.sections
        assertEquals(
            listOf(
                "PERIOD_HEADING", "REVENUE_AMOUNT", "OPERATING_PROFIT_AMOUNT", "OPERATING_MARGIN",
                "REVENUE_QOQ", "OPERATING_PROFIT_QOQ", "REVENUE_YOY", "OPERATING_PROFIT_YOY", "SOURCE_RECEIPT",
                "INTERP_BOTH_UP", "INTERP_BOTH_UP",
            ),
            sections.map { it.templateId },
        )
        assertEquals(sections.map { it.text }.joinToString(" "), result.interpretation.text)
    }

    @Test
    fun `PARTIAL이고 비교가 건너뛰어지면 해석 sections와 text는 비어 있고 수치와 비교 상태는 그대로 나간다`() {
        // 현재 기간은 영업이익 결측(PARTIAL), 직전 분기는 한도 초과로 건너뜀. 해석은 SKIPPED여야 한다(계약 2.1·2.5절).
        val replies = DartEarningsFixtures.okReplies() + mapOf(
            "2025|11014" to DartEarningsFixtures.ok(revenue = "1,100,000", operatingProfit = null),
            "2025|11012" to DartStatementsResult.Failed(DartToolStatus.LIMIT_EXCEEDED),
        )
        val result = query(service(CountingDartGateway(replies)))

        assertEquals(EarningsQueryStatus.PARTIAL, result.status)
        assertEquals(EarningsInterpretationStatus.SKIPPED, result.interpretation.status)
        assertNull(result.interpretation.text)
        assertTrue(result.interpretation.sections.isEmpty())
        assertEquals("SKIPPED_LIMIT_EXCEEDED", result.analysis!!.comparisons!!.priorYear.name)
        assertNull(result.analysis!!.revenueQoqPct)
    }

    @Test
    fun `직전 분기 조회가 실패하면 직전 분기 판정과 증감 문장은 나가지 않고 비교 상태는 FAILED로 남는다`() {
        // RPL-368 NOTE-1: 판정은 비교 상태(COMPUTED)를 직접 보지 않고 기준 값의 존재로 정한다.
        // 실제 조회 경로에서는 실패한 비교의 값이 비어 있으므로 판정이 나오지 않음을 확인한다(동작 불변 증명).
        val replies = DartEarningsFixtures.okReplies() +
            mapOf("2025|11012" to DartStatementsResult.Failed(DartToolStatus.UPSTREAM_ERROR))
        val result = query(service(CountingDartGateway(replies)))

        assertEquals(EarningsInterpretationStatus.GENERATED, result.interpretation.status)
        assertEquals("FAILED", result.analysis!!.comparisons!!.previousQuarter.name)
        assertNull(result.analysis!!.previousQuarter?.operatingProfitKrw)
        val sections = result.interpretation.sections
        val ids = sections.map { it.templateId }
        assertFalse(ids.contains("REVENUE_QOQ") || ids.contains("OPERATING_PROFIT_QOQ"), ids.toString())
        assertEquals(listOf("INTERP_BOTH_UP"), sections.filter { it.kind == InterpretationKind.INTERPRETATION }.map { it.templateId })
        assertEquals(listOf("UNKNOWN_COMPARISON_FAILED"), sections.filter { it.kind == InterpretationKind.UNKNOWN }.map { it.templateId })
        assertTrue(result.interpretation.text!!.contains("전년 동기 대비 영업이익은 37.50% 증가했습니다."))
    }

    @Test
    fun `DART 한도 초과는 LIMIT_EXCEEDED로 매핑되고 값을 만들지 않는다`() {
        val replies = mapOf("2025|11014" to DartStatementsResult.Failed(DartToolStatus.LIMIT_EXCEEDED))
        val result = query(service(CountingDartGateway(replies)))

        assertEquals(EarningsQueryStatus.LIMIT_EXCEEDED, result.status)
        assertNull(result.analysis!!.current.revenueKrw)
        assertEquals(EarningsInterpretationStatus.SKIPPED, result.interpretation.status)
    }
}
