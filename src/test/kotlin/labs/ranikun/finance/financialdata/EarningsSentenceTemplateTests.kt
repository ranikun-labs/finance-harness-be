package labs.ranikun.finance.financialdata

import labs.ranikun.finance.common.policy.FinanceAdvicePhrases
import labs.ranikun.finance.financialdata.adapter.DeterministicEarningsInterpretationAdapter
import labs.ranikun.finance.financialdata.application.EarningsFacts
import labs.ranikun.finance.financialdata.application.EarningsInterpretationStatus
import labs.ranikun.finance.financialdata.application.EarningsSentenceComposer
import labs.ranikun.finance.financialdata.application.EarningsSentenceTemplate
import labs.ranikun.finance.financialdata.application.InterpretationKind
import labs.ranikun.finance.financialdata.domain.DartComparisonStatus
import labs.ranikun.finance.financialdata.domain.DartComparisonStatuses
import labs.ranikun.finance.financialdata.domain.DartFiscalQuarter
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.DartValueScope
import labs.ranikun.finance.financialdata.domain.FsBasis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * 해석 문장 조립 검증(계약 v2 2.1~2.5절, RPL-362). 모든 문장은 코드가 만든다. 합성 값만 쓴다(실제 기업 아님).
 * 기대 문장은 계약의 고정 문장과 같은 글자로 쓴다.
 */
class EarningsSentenceTemplateTests {

    /** 출처 틀(항상 포함)이 합성 fixture 접수번호로 만드는 문장. */
    private val SRC = "출처는 DART 정기보고서(접수번호 20251114000001)입니다."

    private fun facts(
        period: DartReportPeriod = DartReportPeriod.Q3,
        valueScope: DartValueScope = period.valueScope,
        fiscalQuarter: DartFiscalQuarter? = period.fiscalQuarter,
        revenueQoq: String? = "10.00",
        opQoq: String? = "10.00",
        revenueYoy: String? = "10.00",
        opYoy: String? = "37.50",
        margin: String? = "10.00",
        receipt: String? = DartEarningsFixtures.RCEPT_NO,
        opKrw: Long = 110_000L,
        prevOpKrw: Long? = 100_000L,
        priorOpKrw: Long? = 80_000L,
    ) = EarningsFacts(
        stockCode = DartEarningsFixtures.STOCK_CODE,
        bsnsYear = 2025,
        period = period,
        basis = FsBasis.CONSOLIDATED,
        valueScope = valueScope,
        fiscalQuarter = fiscalQuarter,
        revenueKrw = 1_100_000L,
        operatingProfitKrw = opKrw,
        previousQuarterOperatingProfitKrw = prevOpKrw,
        priorYearOperatingProfitKrw = priorOpKrw,
        operatingMarginPct = margin?.let(::BigDecimal),
        revenueQoqPct = revenueQoq?.let(::BigDecimal),
        operatingProfitQoqPct = opQoq?.let(::BigDecimal),
        revenueYoyPct = revenueYoy?.let(::BigDecimal),
        operatingProfitYoyPct = opYoy?.let(::BigDecimal),
        receiptNo = receipt,
        originalUrl = null,
    )

    private fun compose(ids: List<String>?, f: EarningsFacts = facts()) =
        EarningsSentenceComposer.compose(ids, f)

    /** 증감·판정 입력이 모두 없는 입력. 금액·이익률 틀만 검증할 때 쓴다. */
    private fun noGrowthFacts(
        period: DartReportPeriod = DartReportPeriod.Q3,
        margin: String? = "10.00",
        opKrw: Long = 110_000L,
        receipt: String? = DartEarningsFixtures.RCEPT_NO,
    ) = facts(
        period = period,
        revenueQoq = null,
        opQoq = null,
        revenueYoy = null,
        opYoy = null,
        prevOpKrw = null,
        priorOpKrw = null,
        margin = margin,
        opKrw = opKrw,
        receipt = receipt,
    )

    /** 직전 분기 판정만 보이도록 전년 동기 입력을 끈 입력. */
    private fun qoqOnly(prevOp: Long?, cur: Long, revenueQoq: String?, opQoq: String?) = facts(
        revenueQoq = revenueQoq,
        opQoq = opQoq,
        revenueYoy = null,
        opYoy = null,
        priorOpKrw = null,
        prevOpKrw = prevOp,
        opKrw = cur,
    )

    private fun judgements(f: EarningsFacts) =
        compose(listOf("REVENUE_AMOUNT"), f).sections.filter { it.kind == InterpretationKind.INTERPRETATION }

    @Test
    fun `코드 전용 틀 선택의 해석 문장은 기간 머리문장 뒤에 FACT 순서로 쓰고 판정 문장은 맨 뒤에 붙인다`() {
        val f = facts()
        val result = compose(DeterministicEarningsInterpretationAdapter().selectTemplates(f), f)

        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertEquals(
            "2025년 3분기(3개월) 기준입니다. 매출액은 1,100,000원입니다. 영업이익은 110,000원입니다. " +
                "영업이익률은 10.00%입니다. 직전 분기 대비 매출액은 10.00% 증가했습니다. " +
                "직전 분기 대비 영업이익은 10.00% 증가했습니다. 전년 동기 대비 매출액은 10.00% 증가했습니다. " +
                "전년 동기 대비 영업이익은 37.50% 증가했습니다. $SRC " +
                "직전 분기 대비 매출액과 영업이익이 모두 증가했습니다. 전년 동기 대비 매출액과 영업이익이 모두 증가했습니다.",
            result.text,
        )
    }

    @Test
    fun `보고서 종류별 기간 머리문장은 값이 덮는 기간을 그대로 쓴다`() {
        // RPL-325: H1 손익은 2분기 3개월치다. "반기"로 쓰면 6개월 누적으로 읽힌다.
        val expected = mapOf(
            DartReportPeriod.Q1 to "2025년 1분기 기준입니다. 매출액은 1,100,000원입니다. $SRC",
            DartReportPeriod.H1 to "2025년 2분기(3개월) 기준입니다. 매출액은 1,100,000원입니다. $SRC",
            DartReportPeriod.Q3 to "2025년 3분기(3개월) 기준입니다. 매출액은 1,100,000원입니다. $SRC",
            DartReportPeriod.ANNUAL to "2025년 사업연도(12개월) 기준입니다. 매출액은 1,100,000원입니다. $SRC",
        )
        for ((period, text) in expected) {
            val result = compose(listOf("REVENUE_AMOUNT"), noGrowthFacts(period = period))
            assertEquals(EarningsInterpretationStatus.GENERATED, result.status, period.name)
            assertEquals(text, result.text, period.name)
        }
    }

    @Test
    fun `영업이익만 고르거나 영업이익률만 골라도 기간 머리문장이 맨 앞에 붙는다`() {
        val result = compose(listOf("OPERATING_PROFIT_AMOUNT", "OPERATING_MARGIN"), noGrowthFacts())
        assertEquals(
            "2025년 3분기(3개월) 기준입니다. 영업이익은 110,000원입니다. 영업이익률은 10.00%입니다. $SRC",
            result.text,
        )
    }

    @Test
    fun `기간 표기가 보고서 종류와 모순되면 틀 종류와 무관하게 해석 전체를 생략한다`() {
        val mismatches = listOf(
            facts(period = DartReportPeriod.ANNUAL, valueScope = DartValueScope.QUARTER_3M, fiscalQuarter = DartFiscalQuarter.Q3),
            facts(period = DartReportPeriod.H1, fiscalQuarter = DartFiscalQuarter.Q1),
            facts(period = DartReportPeriod.Q1, valueScope = DartValueScope.ANNUAL_12M, fiscalQuarter = null),
        )
        for (f in mismatches) {
            for (ids in listOf(listOf("REVENUE_AMOUNT"), listOf("OPERATING_MARGIN"), listOf("SOURCE_RECEIPT"))) {
                val result = compose(ids, f)
                assertEquals(EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH, result.status, "${f.period.name} $ids")
                assertNull(result.text, "${f.period.name} $ids")
                assertTrue(result.sections.isEmpty(), "${f.period.name} $ids")
            }
        }
    }

    @Test
    fun `증감률 틀은 부호에 따라 증가 감소 또는 0 형식으로 쓴다`() {
        val subjects = mapOf(
            "REVENUE_QOQ" to "직전 분기 대비 매출액",
            "OPERATING_PROFIT_QOQ" to "직전 분기 대비 영업이익",
            "REVENUE_YOY" to "전년 동기 대비 매출액",
            "OPERATING_PROFIT_YOY" to "전년 동기 대비 영업이익",
        )
        for ((id, subject) in subjects) {
            val up = compose(listOf(id), facts(revenueQoq = "10.00", opQoq = "10.00", revenueYoy = "10.00", opYoy = "10.00"))
            assertTrue(up.text!!.contains("${subject}은 10.00% 증가했습니다."), id)

            val down = compose(listOf(id), facts(revenueQoq = "-5.00", opQoq = "-5.00", revenueYoy = "-5.00", opYoy = "-5.00"))
            assertTrue(down.text!!.contains("${subject}은 5.00% 감소했습니다."), id)
            assertEquals(EarningsInterpretationStatus.GENERATED, down.status, id)

            val zero = compose(listOf(id), facts(revenueQoq = "0", opQoq = "0", revenueYoy = "0", opYoy = "0"))
            assertTrue(zero.text!!.contains("${subject} 증감률은 0.00%입니다."), id)
            assertFalse(zero.text!!.contains("0.0%"), id)
        }
    }

    @Test
    fun `사실 값이 있는 증감 계열 틀이 하나라도 선택되면 두 기준의 사실 값 있는 틀을 모두 함께 낸다`() {
        // RPL-327 m3: 같은 기준 짝만 채우면 다른 기준의 변화가 빠진다. QoQ를 고르면 YoY도 나간다.
        val qoq = compose(listOf("REVENUE_QOQ"))
        assertEquals(
            "2025년 3분기(3개월) 기준입니다. 직전 분기 대비 매출액은 10.00% 증가했습니다. " +
                "직전 분기 대비 영업이익은 10.00% 증가했습니다. 전년 동기 대비 매출액은 10.00% 증가했습니다. " +
                "전년 동기 대비 영업이익은 37.50% 증가했습니다. $SRC " +
                "직전 분기 대비 매출액과 영업이익이 모두 증가했습니다. 전년 동기 대비 매출액과 영업이익이 모두 증가했습니다.",
            qoq.text,
        )
        val yoy = compose(listOf("OPERATING_PROFIT_YOY"))
        assertTrue(yoy.text!!.contains("직전 분기 대비 영업이익은 10.00% 증가했습니다."), yoy.text)
        assertTrue(yoy.text!!.contains("전년 동기 대비 매출액은 10.00% 증가했습니다."), yoy.text)
    }

    @Test
    fun `반례 QoQ 매출 증가와 영업이익 흑자에서 적자 전환은 150퍼센트 감소가 아니라 전환 문장이다`() {
        // 100 → -50: 증감률로 쓰면 "150% 감소"로 읽힌다. 기준 흑자·이번 적자는 판정 문장만 쓴다(계약 2.2절 1번).
        val f = facts(revenueQoq = "10.00", opQoq = null, opYoy = null, prevOpKrw = 100L, opKrw = -50L)
        val result = compose(listOf("REVENUE_QOQ"), f)
        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertTrue(result.text!!.contains("직전 분기 대비 영업이익은 흑자에서 적자로 전환했습니다."), result.text)
        assertTrue(result.text!!.contains("직전 분기 대비 매출액은 10.00% 증가했습니다."), result.text)
        assertFalse(result.text!!.contains("150"), result.text)
    }

    @Test
    fun `값이 없는 증감 틀만 고르면 사실 값이 있는 다른 증감 문장이 항상 나간다`() {
        val f = facts(revenueYoy = null, opYoy = null, priorOpKrw = null)
        val result = compose(listOf("REVENUE_YOY"), f)
        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertTrue(result.text!!.contains("직전 분기 대비 매출액은 10.00% 증가했습니다."), result.text)
        assertFalse(result.text!!.contains("전년 동기 대비"), result.text)
    }

    @Test
    fun `금액 틀만 골라도 사실 값이 있는 증감과 판정 문장이 항상 포함된다`() {
        // RPL-327 P2 (F3): 금액 틀만 선택해도 악화 사실(적자 전환)이 숨지 않는다.
        val f = facts(prevOpKrw = 100L, opKrw = -50L, opQoq = null, opYoy = null)
        val result = compose(listOf("REVENUE_AMOUNT"), f)
        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertTrue(result.text!!.contains("직전 분기 대비 영업이익은 흑자에서 적자로 전환했습니다."), result.text)
        assertTrue(result.text!!.contains("전년 동기 대비 영업이익은 흑자에서 적자로 전환했습니다."), result.text)
        assertTrue(result.text!!.contains("직전 분기 대비 매출액은 10.00% 증가했습니다."), result.text)
    }

    @Test
    fun `P1 두 기준의 영업이익 전환 문장은 모델이 QoQ와 금액을 고르면 모두 나온다`() {
        val f = facts(prevOpKrw = 100L, opKrw = -50L, opQoq = null, opYoy = null)
        val result = compose(listOf("OPERATING_PROFIT_QOQ", "REVENUE_AMOUNT"), f)
        assertTrue(result.text!!.contains("직전 분기 대비 영업이익은 흑자에서 적자로 전환했습니다."), result.text)
        assertTrue(result.text!!.contains("전년 동기 대비 영업이익은 흑자에서 적자로 전환했습니다."), result.text)
    }

    @Test
    fun `P3 영업이익이 0으로 줄면 100퍼센트 감소로 쓰고 전환 문장은 만들지 않는다`() {
        // 100 → 0: 증감률 -100.00%는 감소 문장, 0은 흑자도 적자도 아니라 전환 문장이 없다.
        val f = facts(prevOpKrw = 100L, opKrw = 0L, opQoq = "-100.00", priorOpKrw = 80_000L, opYoy = "-100.00")
        val result = compose(listOf("REVENUE_QOQ"), f)
        assertTrue(result.text!!.contains("직전 분기 대비 영업이익은 100.00% 감소했습니다."), result.text)
        assertTrue(result.text!!.contains("전년 동기 대비 영업이익은 100.00% 감소했습니다."), result.text)
        assertFalse(result.text!!.contains("적자"), result.text)
        assertFalse(result.text!!.contains("흑자"), result.text)
    }

    @Test
    fun `금액 틀만 골라도 출처 문장이 항상 포함된다`() {
        val result = compose(listOf("REVENUE_AMOUNT"), noGrowthFacts())
        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertEquals(
            "2025년 3분기(3개월) 기준입니다. 매출액은 1,100,000원입니다. $SRC",
            result.text,
        )
    }

    @Test
    fun `접수번호 사실 값이 없으면 출처 문장만 빠진다`() {
        val result = compose(listOf("REVENUE_AMOUNT"), noGrowthFacts(receipt = null))
        assertEquals("2025년 3분기(3개월) 기준입니다. 매출액은 1,100,000원입니다.", result.text)
    }

    @Test
    fun `P4 연간 값에 직전 분기 값이 있어도 직전 분기 문장과 판정은 나오지 않는다`() {
        // RPL-327 P4 (N1 방어): 합성 입력에 QoQ가 있어도 ANNUAL_12M이면 QoQ 문장과 판정이 없다.
        val f = facts(
            period = DartReportPeriod.ANNUAL,
            revenueQoq = "10.00",
            opQoq = "10.00",
            prevOpKrw = -100L,
            opKrw = 50L,
        )
        assertNull(EarningsSentenceTemplate.REVENUE_QOQ.render(f))
        assertNull(EarningsSentenceTemplate.OPERATING_PROFIT_QOQ.render(f))
        val result = compose(listOf("REVENUE_AMOUNT"), f)
        assertFalse(result.text!!.contains("직전 분기"), result.text)
    }

    @Test
    fun `반례 QoQ 감소와 YoY 증가를 고르면 QoQ 문장도 포함된다`() {
        val f = facts(revenueQoq = "-20.00", opQoq = "-20.00", revenueYoy = "5.00", opYoy = "5.00")
        val result = compose(listOf("REVENUE_YOY"), f)
        assertTrue(result.text!!.contains("직전 분기 대비 매출액은 20.00% 감소했습니다."), result.text)
        assertTrue(result.text!!.contains("직전 분기 대비 영업이익은 20.00% 감소했습니다."), result.text)
        assertTrue(result.text!!.contains("전년 동기 대비 매출액은 5.00% 증가했습니다."), result.text)
    }

    // ---- 계약 2.2절 INTERPRETATION 틀 ----

    @Test
    fun `흑자에서 적자로 바뀌면 전환 문장 하나만 쓰고 증감률 문장으로 바꾸지 않는다`() {
        val j = judgements(qoqOnly(prevOp = 100L, cur = -50L, revenueQoq = "10.00", opQoq = null))
        assertEquals(1, j.size)
        assertEquals("INTERP_TURN_TO_LOSS", j[0].templateId)
        assertEquals("직전 분기 대비 영업이익은 흑자에서 적자로 전환했습니다.", j[0].text)
    }

    @Test
    fun `적자에서 흑자로 바뀌면 전환 문장을 쓴다`() {
        val j = judgements(qoqOnly(prevOp = -100L, cur = 50L, revenueQoq = "10.00", opQoq = null))
        assertEquals(listOf("INTERP_TURN_TO_PROFIT"), j.map { it.templateId })
        assertEquals("직전 분기 대비 영업이익은 적자에서 흑자로 전환했습니다.", j[0].text)
    }

    @Test
    fun `적자가 이어지면 적자 지속 문장을 쓰고 적자 폭의 증감은 말하지 않는다`() {
        val j = judgements(qoqOnly(prevOp = -100L, cur = -50L, revenueQoq = "10.00", opQoq = null))
        assertEquals(listOf("INTERP_LOSS_CONTINUES"), j.map { it.templateId })
        assertEquals("직전 분기 대비 영업이익은 적자가 이어졌습니다.", j[0].text)
    }

    @Test
    fun `매출과 영업이익이 모두 증가하면 모두 증가 문장을 쓴다`() {
        val j = judgements(qoqOnly(prevOp = 100L, cur = 110L, revenueQoq = "10.00", opQoq = "10.00"))
        assertEquals(listOf("INTERP_BOTH_UP"), j.map { it.templateId })
        assertEquals("직전 분기 대비 매출액과 영업이익이 모두 증가했습니다.", j[0].text)
    }

    @Test
    fun `매출과 영업이익이 모두 감소하면 모두 감소 문장을 쓴다`() {
        val j = judgements(qoqOnly(prevOp = 100L, cur = 95L, revenueQoq = "-5.00", opQoq = "-5.00"))
        assertEquals(listOf("INTERP_BOTH_DOWN"), j.map { it.templateId })
        assertEquals("직전 분기 대비 매출액과 영업이익이 모두 감소했습니다.", j[0].text)
    }

    @Test
    fun `매출은 증가하고 영업이익은 감소하면 엇갈림 문장을 쓴다`() {
        val j = judgements(qoqOnly(prevOp = 100L, cur = 80L, revenueQoq = "10.00", opQoq = "-20.00"))
        assertEquals(listOf("INTERP_REVENUE_UP_PROFIT_DOWN"), j.map { it.templateId })
        assertEquals("직전 분기 대비 매출액은 증가했지만 영업이익은 감소했습니다.", j[0].text)
    }

    @Test
    fun `매출은 감소하고 영업이익은 증가하면 반대 엇갈림 문장을 쓴다`() {
        val j = judgements(qoqOnly(prevOp = 100L, cur = 120L, revenueQoq = "-10.00", opQoq = "20.00"))
        assertEquals(listOf("INTERP_REVENUE_DOWN_PROFIT_UP"), j.map { it.templateId })
        assertEquals("직전 분기 대비 매출액은 감소했지만 영업이익은 증가했습니다.", j[0].text)
    }

    @Test
    fun `두 표시값이 모두 0 00퍼센트이면 변화 없음 문장을 쓴다`() {
        val j = judgements(qoqOnly(prevOp = 100L, cur = 100L, revenueQoq = "0.00", opQoq = "0.00"))
        assertEquals(listOf("INTERP_NO_CHANGE"), j.map { it.templateId })
        assertEquals("직전 분기 대비 매출액과 영업이익의 증감률은 모두 0.00%입니다.", j[0].text)
    }

    @Test
    fun `반올림으로 0 00퍼센트가 된 음수 표시값도 변화 없음으로 쓰고 방향어를 붙이지 않는다`() {
        val j = judgements(qoqOnly(prevOp = 100L, cur = 100L, revenueQoq = "-0.00", opQoq = "0.00"))
        assertEquals(listOf("INTERP_NO_CHANGE"), j.map { it.templateId })
        assertFalse(j[0].text.contains("증가"), j[0].text)
        assertFalse(j[0].text.contains("감소"), j[0].text)
    }

    @Test
    fun `한쪽만 0 00퍼센트이면 판정 문장을 만들지 않는다`() {
        val j = judgements(qoqOnly(prevOp = 100L, cur = 100L, revenueQoq = "0.00", opQoq = "10.00"))
        assertTrue(j.isEmpty(), j.toString())
        val j2 = judgements(qoqOnly(prevOp = 100L, cur = 110L, revenueQoq = "10.00", opQoq = "0.00"))
        assertTrue(j2.isEmpty(), j2.toString())
    }

    @Test
    fun `기준 영업이익이 0이면 전환 문장도 지속 문장도 만들지 않는다`() {
        val toLoss = judgements(qoqOnly(prevOp = 0L, cur = -50L, revenueQoq = "10.00", opQoq = null))
        assertTrue(toLoss.isEmpty(), toLoss.toString())
        val toProfit = judgements(qoqOnly(prevOp = 0L, cur = 50L, revenueQoq = "10.00", opQoq = null))
        assertTrue(toProfit.isEmpty(), toProfit.toString())
    }

    @Test
    fun `기준 영업이익이 null이면 0으로 보지 않고 판정하지 않는다`() {
        val j = judgements(qoqOnly(prevOp = null, cur = -50L, revenueQoq = "10.00", opQoq = null))
        assertTrue(j.isEmpty(), j.toString())
        val j2 = judgements(qoqOnly(prevOp = null, cur = 50L, revenueQoq = "10.00", opQoq = null))
        assertTrue(j2.isEmpty(), j2.toString())
    }

    @Test
    fun `전년 동기 판정은 전년 동기 대비 라벨과 전년 기준 영업이익을 쓴다`() {
        val f = facts(
            revenueQoq = null, opQoq = null,
            revenueYoy = "-10.00", opYoy = "20.00",
            prevOpKrw = null, priorOpKrw = 100L, opKrw = 120L,
        )
        val j = judgements(f)
        assertEquals(listOf("INTERP_REVENUE_DOWN_PROFIT_UP"), j.map { it.templateId })
        assertEquals("전년 동기 대비 매출액은 감소했지만 영업이익은 증가했습니다.", j[0].text)
    }

    @Test
    fun `연간 값의 전년 판정은 전년 대비 라벨을 쓴다`() {
        val f = facts(period = DartReportPeriod.ANNUAL, revenueQoq = null, opQoq = null, revenueYoy = "10.00", opYoy = "37.50")
        val j = judgements(f)
        assertEquals(listOf("INTERP_BOTH_UP"), j.map { it.templateId })
        assertEquals("전년 대비 매출액과 영업이익이 모두 증가했습니다.", j[0].text)
    }

    @Test
    fun `판정 문장은 기준별로 최대 하나이고 직전 분기가 먼저 나온다`() {
        val result = compose(listOf("REVENUE_AMOUNT"), facts())
        val kinds = result.sections.filter { it.kind == InterpretationKind.INTERPRETATION }.map { it.templateId }
        assertEquals(listOf("INTERP_BOTH_UP", "INTERP_BOTH_UP"), kinds)
        assertTrue(result.sections.last().kind == InterpretationKind.INTERPRETATION)
    }

    // ---- 계약 2.1절 sections 순서와 text 연결 ----

    @Test
    fun `sections 순서는 FACT 머리문장 금액 이익률 증감 출처 다음 판정 다음 알 수 없음이다`() {
        val f = facts(
            revenueQoq = "10.00", opQoq = null,
            revenueYoy = null, opYoy = null,
            prevOpKrw = 100L, priorOpKrw = null, opKrw = -50L,
            receipt = DartEarningsFixtures.RCEPT_NO,
        ).copy(
            comparisons = DartComparisonStatuses(
                previousQuarter = DartComparisonStatus.COMPUTED,
                priorYear = DartComparisonStatus.SKIPPED_LIMIT_EXCEEDED,
            ),
        )
        val result = compose(DeterministicEarningsInterpretationAdapter().selectTemplates(f), f)
        assertEquals(
            listOf(
                "PERIOD_HEADING", "REVENUE_AMOUNT", "OPERATING_PROFIT_AMOUNT", "OPERATING_MARGIN",
                "REVENUE_QOQ", "SOURCE_RECEIPT",
                "INTERP_TURN_TO_LOSS",
                "UNKNOWN_COMPARISON_LIMIT",
            ),
            result.sections.map { it.templateId },
        )
        assertEquals(result.sections.map { it.text }.joinToString(" "), result.text)
    }

    @Test
    fun `GENERATED가 아니면 sections는 비어 있고 text는 null이다`() {
        assertTrue(compose(null).sections.isEmpty())
        assertNull(compose(null).text)
        assertTrue(compose(listOf("NO_SUCH_TEMPLATE")).sections.isEmpty())
        assertTrue(compose(listOf("REVENUE_YOY"), noGrowthFacts()).sections.isEmpty())
    }

    // ---- 계약 2.3절 UNKNOWN 틀 ----

    private fun withComparisons(
        previous: DartComparisonStatus,
        prior: DartComparisonStatus,
        period: DartReportPeriod = DartReportPeriod.Q3,
    ): EarningsFacts = facts(period = period).copy(comparisons = DartComparisonStatuses(previous, prior))

    private fun unknownTexts(f: EarningsFacts) =
        compose(listOf("REVENUE_AMOUNT"), f).sections.filter { it.kind == InterpretationKind.UNKNOWN }.map { it.templateId to it.text }

    @Test
    fun `비교가 실패하면 알 수 없음 문장을 기준별로 쓴다`() {
        val u = unknownTexts(withComparisons(DartComparisonStatus.FAILED, DartComparisonStatus.FAILED))
        assertEquals(
            listOf(
                "UNKNOWN_COMPARISON_FAILED" to "직전 분기 대비 비교는 공시 자료를 가져오지 못해 알 수 없습니다.",
                "UNKNOWN_COMPARISON_FAILED" to "전년 동기 대비 비교는 공시 자료를 가져오지 못해 알 수 없습니다.",
            ),
            u,
        )
    }

    @Test
    fun `한도 초과와 시간 예산 건너뜀은 각자의 알 수 없음 문장을 쓴다`() {
        val u = unknownTexts(withComparisons(DartComparisonStatus.SKIPPED_LIMIT_EXCEEDED, DartComparisonStatus.SKIPPED_TIME_BUDGET))
        assertEquals(
            listOf(
                "UNKNOWN_COMPARISON_LIMIT" to "직전 분기 대비 비교는 DART 일일 조회 한도 때문에 조회하지 않아 알 수 없습니다.",
                "UNKNOWN_COMPARISON_TIME" to "전년 동기 대비 비교는 응답 시간 제한 때문에 조회하지 않아 알 수 없습니다.",
            ),
            u,
        )
    }

    @Test
    fun `계산됐거나 해당 없는 비교는 알 수 없음 문장을 만들지 않는다`() {
        assertTrue(unknownTexts(withComparisons(DartComparisonStatus.COMPUTED, DartComparisonStatus.COMPUTED)).isEmpty())
        assertTrue(
            unknownTexts(withComparisons(DartComparisonStatus.NOT_APPLICABLE, DartComparisonStatus.COMPUTED, DartReportPeriod.Q1))
                .isEmpty(),
        )
    }

    @Test
    fun `연간 값에서는 직전 분기 알 수 없음 문장을 만들지 않는다`() {
        val u = unknownTexts(withComparisons(DartComparisonStatus.FAILED, DartComparisonStatus.COMPUTED, DartReportPeriod.ANNUAL))
        assertEquals(emptyList<Pair<String, String>>(), u.filter { it.first == "UNKNOWN_COMPARISON_FAILED" && it.second.startsWith("직전") })
    }

    @Test
    fun `알 수 없음 문장만 있고 분석 문장이 없으면 전체를 생략한다`() {
        val f = noGrowthFacts().copy(
            comparisons = DartComparisonStatuses(DartComparisonStatus.FAILED, DartComparisonStatus.FAILED),
        )
        val result = compose(listOf("REVENUE_YOY"), f)
        assertEquals(EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH, result.status)
        assertTrue(result.sections.isEmpty())
    }

    // ---- 출처만 남는 경우와 틀 ID 방어 ----

    @Test
    fun `출처만 남는 경우는 분석 문장이 없으므로 OMITTED_NUMERIC_MISMATCH다`() {
        val result = compose(listOf("SOURCE_RECEIPT"), noGrowthFacts(margin = null))
        assertEquals(EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH, result.status)
        assertNull(result.text)
    }

    @Test
    fun `가짜 모델 선택은 사실 값이 있는 틀만 고른다`() {
        val ids = DeterministicEarningsInterpretationAdapter().selectTemplates(facts(revenueYoy = null, receipt = null))
        assertFalse(ids.contains("REVENUE_YOY"))
        assertFalse(ids.contains("SOURCE_RECEIPT"))
    }

    @Test
    fun `알 수 없는 틀 ID 중복 ID 빈 목록은 허용 목록 밖이라 버린다`() {
        assertEquals(EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION, compose(listOf("NO_SUCH_TEMPLATE")).status)
        assertEquals(
            EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION,
            compose(listOf("OPERATING_MARGIN", "OPERATING_MARGIN")).status,
        )
        assertEquals(EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION, compose(emptyList()).status)
        assertEquals(EarningsInterpretationStatus.UNAVAILABLE, compose(null).status)
    }

    @Test
    fun `폐지된 판정 틀 ID와 자유 문장 반례는 허용 목록 밖으로 버린다`() {
        // 판정 문장은 v2에서 INTERPRETATION 틀로 옮겼다. 예전 전환 틀 ID나 자유 문장은 모델이 내도 나갈 수 없다.
        val counterexamples = listOf(
            "OPERATING_PROFIT_QOQ_TURN",
            "OPERATING_PROFIT_YOY_TURN",
            "INTERP_BOTH_UP",
            "UNKNOWN_COMPARISON_LIMIT",
            "영업이익이 크게 불었습니다.",
            "영업이익이 꺾였습니다.",
            "영업이익이 뛰었습니다.",
            "영업이익은 적자로 전환했습니다.",
            "영업이익 증감률은 -5.00%로 뛰었습니다.",
            "전년 동기 대비 매출액은 감소했습니다.",
            "매출총이익은 1,100,000원입니다.",
            "매출액은 1,100,000달러입니다.",
            "매수를 추천합니다.",
        )
        for (text in counterexamples) {
            assertEquals(EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION, compose(listOf(text)).status, text)
        }
    }

    @Test
    fun `출력 순서는 모델이 고른 순서와 무관하게 틀 정의 순서로 고정된다`() {
        val result = compose(listOf("SOURCE_RECEIPT", "OPERATING_MARGIN"), noGrowthFacts())
        assertEquals(
            "2025년 3분기(3개월) 기준입니다. 영업이익률은 10.00%입니다. $SRC",
            result.text,
        )
    }

    @Test
    fun `영업이익 금액과 비율 틀은 음수 부호를 그대로 쓴다`() {
        val f = noGrowthFacts(margin = "-5.00", opKrw = -10_000L)
        val result = compose(listOf("OPERATING_PROFIT_AMOUNT", "OPERATING_MARGIN"), f)
        assertEquals(
            "2025년 3분기(3개월) 기준입니다. 영업이익은 -10,000원입니다. 영업이익률은 -5.00%입니다. $SRC",
            result.text,
        )
    }

    @Test
    fun `사실 값이 없는 틀은 생략하고 남은 틀만 쓴다`() {
        val result = compose(listOf("REVENUE_YOY", "OPERATING_MARGIN"), noGrowthFacts())
        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertEquals("2025년 3분기(3개월) 기준입니다. 영업이익률은 10.00%입니다. $SRC", result.text)
    }

    @Test
    fun `고른 틀과 증감 사실이 모두 없으면 출처만 남기지 않고 전체를 생략한다`() {
        val result = compose(listOf("REVENUE_YOY"), noGrowthFacts())
        assertEquals(EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH, result.status)
        assertEquals(null, result.text)
    }

    @Test
    fun `모든 문장은 투자 권유 어휘와 계약 금지 어휘를 포함하지 않는다`() {
        val policy = Regex(
            "${FinanceAdvicePhrases.KOREAN}|${FinanceAdvicePhrases.ENGLISH}|성장|개선|악화|호조|부진|회복|전망|기대|사실상 변화",
            RegexOption.IGNORE_CASE,
        )
        val sets = listOf(
            facts(),
            facts(revenueQoq = "-5.00", opQoq = "-5.00", revenueYoy = "-5.00", opYoy = "-5.00", margin = "-5.00", opKrw = -1L),
            facts(revenueQoq = "0", opQoq = "0", revenueYoy = "0", opYoy = "0", margin = "0", receipt = null),
            facts(period = DartReportPeriod.ANNUAL),
            facts(period = DartReportPeriod.H1),
            facts(prevOpKrw = 100L, opKrw = -50L, priorOpKrw = -100L),
            facts(prevOpKrw = -100L, opKrw = -50L, priorOpKrw = -100L),
            facts(prevOpKrw = -100L, opKrw = 50L, priorOpKrw = -100L),
            facts(prevOpKrw = 100L, opKrw = 80L, opQoq = "-20.00", revenueQoq = "10.00"),
        ).map { it.copy(comparisons = DartComparisonStatuses(DartComparisonStatus.FAILED, DartComparisonStatus.SKIPPED_LIMIT_EXCEEDED)) }
        // 빠졌던 틀을 만드는 입력: 두 기준 모두 하락, 매출 하락·영업이익 상승, 전년 동기 시간 예산 건너뜀(UNKNOWN_COMPARISON_TIME).
        val extra = listOf(
            facts(prevOpKrw = 100L, opKrw = 95L, revenueQoq = "-5.00", opQoq = "-5.00")
                .copy(comparisons = DartComparisonStatuses(DartComparisonStatus.FAILED, DartComparisonStatus.SKIPPED_LIMIT_EXCEEDED)),
            facts(prevOpKrw = 100L, opKrw = 120L, revenueQoq = "-10.00", opQoq = "20.00")
                .copy(comparisons = DartComparisonStatuses(DartComparisonStatus.FAILED, DartComparisonStatus.SKIPPED_LIMIT_EXCEEDED)),
            facts().copy(comparisons = DartComparisonStatuses(DartComparisonStatus.COMPUTED, DartComparisonStatus.SKIPPED_TIME_BUDGET)),
        )
        // 계약 2.2·2.3절의 판정 틀 8종, 알 수 없음 틀 3종, FACT 틀 전부와 머리문장. 이 집합과 생성 결과가 정확히 같아야 한다.
        val allTemplateIds = EarningsSentenceTemplate.entries.map { it.name }.toSet() + setOf(
            "PERIOD_HEADING",
            "INTERP_TURN_TO_LOSS", "INTERP_TURN_TO_PROFIT", "INTERP_LOSS_CONTINUES", "INTERP_BOTH_UP",
            "INTERP_BOTH_DOWN", "INTERP_REVENUE_UP_PROFIT_DOWN", "INTERP_REVENUE_DOWN_PROFIT_UP", "INTERP_NO_CHANGE",
            "UNKNOWN_COMPARISON_LIMIT", "UNKNOWN_COMPARISON_TIME", "UNKNOWN_COMPARISON_FAILED",
        )
        val produced = mutableSetOf<String>()
        for (f in sets + extra) {
            val result = compose(DeterministicEarningsInterpretationAdapter().selectTemplates(f), f)
            assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
            for (section in result.sections) {
                assertFalse(policy.containsMatchIn(section.text), "${section.templateId}: ${section.text}")
                produced += section.templateId
            }
        }
        assertEquals(allTemplateIds, produced, "생성된 틀 ID 집합이 전체 틀 ID 집합과 다르다")
    }
}
