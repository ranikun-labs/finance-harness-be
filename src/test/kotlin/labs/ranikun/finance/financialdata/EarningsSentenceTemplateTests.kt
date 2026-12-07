package labs.ranikun.finance.financialdata

import labs.ranikun.finance.common.policy.FinanceAdvicePhrases
import labs.ranikun.finance.financialdata.adapter.DeterministicEarningsInterpretationAdapter
import labs.ranikun.finance.financialdata.application.EarningsFacts
import labs.ranikun.finance.financialdata.application.EarningsInterpretationStatus
import labs.ranikun.finance.financialdata.application.EarningsSentenceComposer
import labs.ranikun.finance.financialdata.application.EarningsSentenceTemplate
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
 * RPL-315 재설계 + RPL-325 기간·증감 표현 + RPL-327 기간 머리문장·적자 전환·증감 계열 전체 포함 검증.
 * 해석 문장은 코드가 소유한 틀로만 만든다. 모델은 틀 ID 목록만 고른다. 합성 값만 쓴다(실제 기업 아님).
 */
class EarningsSentenceTemplateTests {

    /** 출처 틀(항상 포함)이 합성 fixture 접수번호로 만드는 문장. 기대 문자열 끝에 붙인다. */
    private val SRC = " 출처는 DART 정기보고서(접수번호 20251114000001)입니다."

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

    /** 증감·전환 사실 값이 모두 없는 입력. 증감·전환 틀은 항상 나가므로, 금액·이익률 틀만 검증할 때 쓴다(Owner 결정 반영). */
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

    @Test
    fun `가짜 모델의 해석 문장은 기간 머리문장 뒤에 고정된 틀 순서로 정확히 만들어진다`() {
        val f = facts()
        val result = compose(DeterministicEarningsInterpretationAdapter().selectTemplates(f), f)

        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertEquals(
            "2025년 3분기(3개월) 기준입니다. 매출액은 1,100,000원입니다. 영업이익은 110,000원입니다. " +
                "영업이익률은 10.00%입니다. 직전 분기 대비 매출액은 10.00% 증가했습니다. " +
                "직전 분기 대비 영업이익은 10.00% 증가했습니다. 전년 동기 대비 매출액은 10.00% 증가했습니다. " +
                "전년 동기 대비 영업이익은 37.50% 증가했습니다. 출처는 DART 정기보고서(접수번호 20251114000001)입니다.",
            result.text,
        )
    }

    @Test
    fun `보고서 종류별 기간 머리문장은 값이 덮는 기간을 그대로 쓴다`() {
        // RPL-325: H1 손익은 2분기 3개월치다. "반기"로 쓰면 6개월 누적으로 읽힌다.
        val expected = mapOf(
            DartReportPeriod.Q1 to "2025년 1분기 기준입니다. 매출액은 1,100,000원입니다."+SRC,
            DartReportPeriod.H1 to "2025년 2분기(3개월) 기준입니다. 매출액은 1,100,000원입니다."+SRC,
            DartReportPeriod.Q3 to "2025년 3분기(3개월) 기준입니다. 매출액은 1,100,000원입니다."+SRC,
            DartReportPeriod.ANNUAL to "2025년 사업연도(12개월) 기준입니다. 매출액은 1,100,000원입니다."+SRC,
        )
        for ((period, text) in expected) {
            val result = compose(listOf("REVENUE_AMOUNT"), noGrowthFacts(period = period))
            assertEquals(EarningsInterpretationStatus.GENERATED, result.status, period.name)
            assertEquals(text, result.text, period.name)
        }
    }

    @Test
    fun `영업이익만 고르거나 영업이익률만 골라도 기간 머리문장이 맨 앞에 붙는다`() {
        // RPL-327 m1: 기간 표기가 매출 틀에만 있어 빠지던 문제. 틀이 하나라도 선택되면 머리문장을 항상 붙인다.
        val result = compose(listOf("OPERATING_PROFIT_AMOUNT", "OPERATING_MARGIN"), noGrowthFacts())
        assertEquals(
            "2025년 3분기(3개월) 기준입니다. 영업이익은 110,000원입니다. 영업이익률은 10.00%입니다."+SRC,
            result.text,
        )
    }

    @Test
    fun `기간 표기가 보고서 종류와 모순되면 틀 종류와 무관하게 해석 전체를 생략한다`() {
        // 사실 값이 보고서 종류와 다르면 어느 기간인지 알 수 없으므로 머리문장을 만들 수 없고, 해석 전체를 생략한다(fail-closed).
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
        }
    }

    @Test
    fun `사실 값이 있는 증감 계열 틀이 하나라도 선택되면 두 기준의 사실 값 있는 틀을 모두 함께 낸다`() {
        // RPL-327 m3: 같은 기준 짝만 채우면 다른 기준의 변화가 빠진다. QoQ를 고르면 YoY도 나간다.
        val qoq = compose(listOf("REVENUE_QOQ"))
        assertEquals(
            "2025년 3분기(3개월) 기준입니다. 직전 분기 대비 매출액은 10.00% 증가했습니다. " +
                "직전 분기 대비 영업이익은 10.00% 증가했습니다. 전년 동기 대비 매출액은 10.00% 증가했습니다. " +
                "전년 동기 대비 영업이익은 37.50% 증가했습니다."+SRC,
            qoq.text,
        )
        val yoy = compose(listOf("OPERATING_PROFIT_YOY"))
        assertTrue(yoy.text!!.contains("직전 분기 대비 영업이익은 10.00% 증가했습니다."), yoy.text)
        assertTrue(yoy.text!!.contains("전년 동기 대비 매출액은 10.00% 증가했습니다."), yoy.text)
    }

    @Test
    fun `반례 QoQ 매출 증가와 영업이익 흑자에서 적자 전환을 고르면 전환 문장이 포함된다`() {
        // RPL-327 검수 반례 2: 매출 +10%, 영업이익 100 → -50, REVENUE_QOQ만 선택.
        val f = facts(revenueQoq = "10.00", opQoq = null, opYoy = null, prevOpKrw = 100L, opKrw = -50L)
        val result = compose(listOf("REVENUE_QOQ"), f)
        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertTrue(result.text!!.contains("직전 분기 대비 영업이익은 적자로 전환했습니다."), result.text)
        assertTrue(result.text!!.contains("직전 분기 대비 매출액은 10.00% 증가했습니다."), result.text)
    }

    @Test
    fun `값이 없는 증감 틀만 고르면 사실 값이 있는 다른 증감 문장이 항상 나간다`() {
        // RPL-327 F1 (Owner 결정 "증감·전환 항상 포함"): 선택과 무관하게 사실 값 있는 증감 틀은 나간다.
        // 이전 기대값(OMITTED_NUMERIC_MISMATCH)은 "선택한 증감만 나온다" 규칙을 전제로 했으므로 바꾼다.
        val f = facts(revenueYoy = null, opYoy = null, priorOpKrw = null)
        val result = compose(listOf("REVENUE_YOY"), f)
        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertTrue(result.text!!.contains("직전 분기 대비 매출액은 10.00% 증가했습니다."), result.text)
        assertFalse(result.text!!.contains("전년 동기 대비"), result.text)
    }

    @Test
    fun `금액 틀만 골라도 사실 값이 있는 증감과 전환 문장이 항상 포함된다`() {
        // RPL-327 P2 (F3): 금액 틀만 선택해도 악화 사실(적자 전환)이 숨지 않는다.
        val f = facts(prevOpKrw = 100L, opKrw = -50L, opQoq = null, opYoy = null)
        val result = compose(listOf("REVENUE_AMOUNT"), f)
        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertTrue(result.text!!.contains("직전 분기 대비 영업이익은 적자로 전환했습니다."), result.text)
        assertTrue(result.text!!.contains("전년 동기 대비 영업이익은 적자로 전환했습니다."), result.text)
        assertTrue(result.text!!.contains("직전 분기 대비 매출액은 10.00% 증가했습니다."), result.text)
    }

    @Test
    fun `P1 두 기준의 영업이익 전환 문장은 모델이 QoQ와 금액을 고르면 모두 나온다`() {
        // RPL-327 P1: 100 → -50, ["OPERATING_PROFIT_QOQ","REVENUE_AMOUNT"]. 전년 동기도 흑자 80,000 → 적자 -50이므로 전환.
        val f = facts(prevOpKrw = 100L, opKrw = -50L, opQoq = null, opYoy = null)
        val result = compose(listOf("OPERATING_PROFIT_QOQ", "REVENUE_AMOUNT"), f)
        assertTrue(result.text!!.contains("직전 분기 대비 영업이익은 적자로 전환했습니다."), result.text)
        assertTrue(result.text!!.contains("전년 동기 대비 영업이익은 적자로 전환했습니다."), result.text)
    }

    @Test
    fun `P3 영업이익이 0으로 줄면 100퍼센트 감소로 쓰고 전환 문장은 만들지 않는다`() {
        // RPL-327 P3 (F2): 100 → 0. 증감률 -100.00%는 감소 문장, 0은 전환 문장을 만들지 않는다.
        val f = facts(prevOpKrw = 100L, opKrw = 0L, opQoq = "-100.00", priorOpKrw = 80_000L, opYoy = "-100.00")
        val result = compose(listOf("REVENUE_QOQ"), f)
        assertTrue(result.text!!.contains("직전 분기 대비 영업이익은 100.00% 감소했습니다."), result.text)
        assertTrue(result.text!!.contains("전년 동기 대비 영업이익은 100.00% 감소했습니다."), result.text)
        assertFalse(result.text!!.contains("적자"), result.text)
        assertFalse(result.text!!.contains("흑자"), result.text)
    }

    @Test
    fun `금액 틀만 골라도 출처 문장이 항상 포함된다`() {
        // Owner 결정(2026-12-07) "항상 넣기": 출처 문장은 모델 선택과 무관하게 나간다.
        val result = compose(listOf("REVENUE_AMOUNT"), noGrowthFacts())
        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertEquals(
            "2025년 3분기(3개월) 기준입니다. 매출액은 1,100,000원입니다. 출처는 DART 정기보고서(접수번호 20251114000001)입니다.",
            result.text,
        )
    }

    @Test
    fun `접수번호 사실 값이 없으면 출처 문장만 빠진다`() {
        val result = compose(listOf("REVENUE_AMOUNT"), noGrowthFacts(receipt = null))
        assertEquals("2025년 3분기(3개월) 기준입니다. 매출액은 1,100,000원입니다.", result.text)
    }

    @Test
    fun `P4 연간 값에 직전 분기 값이 있어도 직전 분기 문장은 나오지 않는다`() {
        // RPL-327 P4 (N1 방어): 합성 입력에 QoQ가 있어도 ANNUAL_12M이면 QoQ 틀이 null이다.
        val f = facts(
            period = DartReportPeriod.ANNUAL,
            revenueQoq = "10.00",
            opQoq = "10.00",
            prevOpKrw = -100L,
            opKrw = 50L,
        )
        assertNull(EarningsSentenceTemplate.REVENUE_QOQ.render(f))
        assertNull(EarningsSentenceTemplate.OPERATING_PROFIT_QOQ.render(f))
        assertNull(EarningsSentenceTemplate.OPERATING_PROFIT_QOQ_TURN.render(f))
        val result = compose(listOf("REVENUE_AMOUNT"), f)
        assertFalse(result.text!!.contains("직전 분기"), result.text)
    }

    @Test
    fun `반례 QoQ 감소와 YoY 증가를 고르면 QoQ 문장도 포함된다`() {
        // RPL-327 검수 반례 3: QoQ -20%, YoY +5%, REVENUE_YOY만 선택.
        val f = facts(revenueQoq = "-20.00", opQoq = "-20.00", revenueYoy = "5.00", opYoy = "5.00")
        val result = compose(listOf("REVENUE_YOY"), f)
        assertTrue(result.text!!.contains("직전 분기 대비 매출액은 20.00% 감소했습니다."), result.text)
        assertTrue(result.text!!.contains("직전 분기 대비 영업이익은 20.00% 감소했습니다."), result.text)
        assertTrue(result.text!!.contains("전년 동기 대비 매출액은 5.00% 증가했습니다."), result.text)
    }

    @Test
    fun `적자 전환 틀은 기준과 이번 값의 부호 조합에 따라 세 가지 고정 문장 중 하나를 쓴다`() {
        val qoqTurn = EarningsSentenceTemplate.OPERATING_PROFIT_QOQ_TURN
        val yoyTurn = EarningsSentenceTemplate.OPERATING_PROFIT_YOY_TURN
        assertEquals(
            "직전 분기 대비 영업이익은 적자로 전환했습니다.",
            qoqTurn.render(facts(prevOpKrw = 100L, opKrw = -50L)),
        )
        assertEquals(
            "직전 분기 대비 영업이익은 흑자로 전환했습니다.",
            qoqTurn.render(facts(prevOpKrw = -100L, opKrw = 50L)),
        )
        assertEquals(
            "직전 분기 대비 영업이익은 적자가 이어졌습니다.",
            qoqTurn.render(facts(prevOpKrw = -100L, opKrw = -50L)),
        )
        assertEquals(
            "전년 동기 대비 영업이익은 적자로 전환했습니다.",
            yoyTurn.render(facts(priorOpKrw = 100L, opKrw = -50L)),
        )
        assertEquals(
            "전년 동기 대비 영업이익은 흑자로 전환했습니다.",
            yoyTurn.render(facts(priorOpKrw = -100L, opKrw = 50L)),
        )
        assertEquals(
            "전년 동기 대비 영업이익은 적자가 이어졌습니다.",
            yoyTurn.render(facts(priorOpKrw = -100L, opKrw = -50L)),
        )
    }

    @Test
    fun `적자 전환 틀은 0이 끼면 문장을 만들지 않고 둘 다 양수면 증감률 틀에 맡긴다`() {
        // 0은 흑자도 적자도 아니므로 전환 문장이 없다. 기준 0이면 증감률도 만들 수 없다(영업이익 증감률 pct는 null).
        val qoqTurn = EarningsSentenceTemplate.OPERATING_PROFIT_QOQ_TURN
        assertNull(qoqTurn.render(facts(prevOpKrw = 0L, opKrw = -50L)))
        assertNull(qoqTurn.render(facts(prevOpKrw = -100L, opKrw = 0L)))
        assertNull(qoqTurn.render(facts(prevOpKrw = null, opKrw = -50L)))
        assertNull(qoqTurn.render(facts(prevOpKrw = 100L, opKrw = 50L)))
    }

    @Test
    fun `연간 값의 전년 비교는 전년 대비로 쓴다`() {
        // 연간 값은 직전 분기 비교가 없으므로(DartEarningsTool) QoQ 사실 값을 null로 둔다.
        val f = facts(period = DartReportPeriod.ANNUAL, revenueQoq = null, opQoq = null, revenueYoy = "10.00", opYoy = "37.50")
        val result = compose(listOf("REVENUE_YOY"), f)
        assertEquals(
            "2025년 사업연도(12개월) 기준입니다. 전년 대비 매출액은 10.00% 증가했습니다. 전년 대비 영업이익은 37.50% 증가했습니다."+SRC,
            result.text,
        )
        assertFalse(result.text!!.contains("전년 동기"), result.text)
    }

    @Test
    fun `짝의 사실 값이 없으면 있는 쪽만 쓴다`() {
        val result = compose(listOf("REVENUE_QOQ"), facts(opQoq = null))
        // 매출 QoQ를 고르면 사실 값이 있는 증감 틀(YoY 매출·영업이익 포함)이 모두 나간다. 영업이익 QoQ는 값이 없어 빠진다.
        assertEquals(
            "2025년 3분기(3개월) 기준입니다. 직전 분기 대비 매출액은 10.00% 증가했습니다. " +
                "전년 동기 대비 매출액은 10.00% 증가했습니다. 전년 동기 대비 영업이익은 37.50% 증가했습니다." + SRC,
            result.text,
        )
    }

    @Test
    fun `출력 순서는 모델이 고른 순서와 무관하게 틀 정의 순서로 고정된다`() {
        val result = compose(listOf("SOURCE_RECEIPT", "OPERATING_MARGIN"), noGrowthFacts())
        assertEquals(
            "2025년 3분기(3개월) 기준입니다. 영업이익률은 10.00%입니다. 출처는 DART 정기보고서(접수번호 20251114000001)입니다.",
            result.text,
        )
    }

    @Test
    fun `영업이익 금액과 비율 틀은 음수 부호를 그대로 쓴다`() {
        val f = noGrowthFacts(margin = "-5.00", opKrw = -10_000L)
        val result = compose(listOf("OPERATING_PROFIT_AMOUNT", "OPERATING_MARGIN"), f)
        assertEquals(
            "2025년 3분기(3개월) 기준입니다. 영업이익은 -10,000원입니다. 영업이익률은 -5.00%입니다."+SRC,
            result.text,
        )
    }

    @Test
    fun `사실 값이 없는 틀은 생략하고 남은 틀만 쓴다`() {
        val f = noGrowthFacts()
        val result = compose(listOf("REVENUE_YOY", "OPERATING_MARGIN"), f)
        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertEquals("2025년 3분기(3개월) 기준입니다. 영업이익률은 10.00%입니다."+SRC, result.text)
    }

    @Test
    fun `고른 틀과 증감 사실이 모두 없으면 출처 문장만 남는다`() {
        // Owner 결정(출처 항상 넣기)에 따른 결과. 분석 문장 없이 출처만 나간다. 이 동작을 바꿀지는 Owner 확인 대상이다.
        val f = noGrowthFacts()
        val result = compose(listOf("REVENUE_YOY"), f)
        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertEquals("2025년 3분기(3개월) 기준입니다."+SRC, result.text)
    }

    @Test
    fun `가짜 모델은 사실 값이 있는 틀만 고른다`() {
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
    fun `R1 및 Delta 반례 문장을 틀 ID 자리에 넣어도 허용 목록 밖으로 버린다`() {
        // 모델은 ID만 고를 수 있다. 자유 문장 반례는 ID로 인식되지 않아 응답에 나갈 수 없다.
        val counterexamples = listOf(
            "영업이익이 크게 불었습니다.", // V1
            "영업이익이 꺾였습니다.", // V2
            "영업이익이 뛰었습니다.", // V3
            "영업이익이 내려앉았습니다.", // V4
            "영업이익이 주춤했습니다.", // V5
            "영업이익은 적자로 전환했습니다.", // V6
            "영업이익 증감률은 -5.00%로 뛰었습니다.", // V7
            "매출액이 많아졌습니다.", // N1
            "전년 동기 대비 매출액 증감률은 10.00%로 증가했습니다.", // S1
            "전년 동기 대비 매출액은 감소했습니다.", // A
            "매출총이익은 1,100,000원입니다.", // D
            "매출원가는 1,100,000원입니다.", // M
            "매출액 증감률은 10.00%(전년 동기 대비)입니다.", // E
            "매출액은 1,100,000달러입니다.", // H
            "영업이익률은 10.00원입니다.", // P
            "매수를 추천합니다.",
        )
        for (text in counterexamples) {
            assertEquals(EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION, compose(listOf(text)).status, text)
        }
    }

    @Test
    fun `모든 틀 문장은 투자 권유 전망 어휘를 포함하지 않는다`() {
        val policy = Regex(
            "${FinanceAdvicePhrases.KOREAN}|${FinanceAdvicePhrases.ENGLISH}",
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
        )
        for (f in sets) {
            for (template in EarningsSentenceTemplate.entries) {
                val text = template.render(f) ?: continue
                assertFalse(policy.containsMatchIn(text), "${template.name}: $text")
            }
        }
    }
}
