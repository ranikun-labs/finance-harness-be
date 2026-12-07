package labs.ranikun.finance.financialdata

import labs.ranikun.finance.common.policy.FinanceAdvicePhrases
import labs.ranikun.finance.financialdata.adapter.DeterministicEarningsInterpretationAdapter
import labs.ranikun.finance.financialdata.application.EarningsFacts
import labs.ranikun.finance.financialdata.application.EarningsInterpretationPort
import labs.ranikun.finance.financialdata.application.EarningsInterpretationStatus
import labs.ranikun.finance.financialdata.application.EarningsSentenceComposer
import labs.ranikun.finance.financialdata.application.EarningsSentenceTemplate
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.FsBasis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * RPL-315 재설계 검증: 해석 문장은 코드가 소유한 틀로만 만든다. 모델은 틀 ID 목록만 고른다.
 * 합성 값만 쓴다(실제 기업 아님).
 */
class EarningsSentenceTemplateTests {

    private fun facts(
        revenueQoq: String? = "10.00",
        opQoq: String? = "10.00",
        revenueYoy: String? = "10.00",
        opYoy: String? = "37.50",
        margin: String? = "10.00",
        receipt: String? = DartEarningsFixtures.RCEPT_NO,
        opKrw: Long = 110_000L,
    ) = EarningsFacts(
        stockCode = DartEarningsFixtures.STOCK_CODE,
        bsnsYear = 2025,
        period = DartReportPeriod.Q3,
        basis = FsBasis.CONSOLIDATED,
        revenueKrw = 1_100_000L,
        operatingProfitKrw = opKrw,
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

    @Test
    fun `가짜 모델의 해석 문장은 고정된 틀 순서로 정확히 만들어진다`() {
        val f = facts()
        val result = compose(DeterministicEarningsInterpretationAdapter().selectTemplates(f), f)

        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertEquals(
            "2025년 3분기 기준 매출액은 1,100,000원입니다. 영업이익은 110,000원입니다. " +
                "영업이익률은 10.00%입니다. 직전 분기 대비 매출액은 10.00% 증가했습니다. " +
                "직전 분기 대비 영업이익은 10.00% 증가했습니다. 전년 동기 대비 매출액은 10.00% 증가했습니다. " +
                "전년 동기 대비 영업이익은 37.50% 증가했습니다. 출처는 DART 정기보고서(접수번호 20251114000001)입니다.",
            result.text,
        )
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
            assertEquals("${subject}은 10.00% 증가했습니다.", up.text, id)

            val down = compose(listOf(id), facts(revenueQoq = "-5.00", opQoq = "-5.00", revenueYoy = "-5.00", opYoy = "-5.00"))
            assertEquals("${subject}은 5.00% 감소했습니다.", down.text, id)
            assertEquals(EarningsInterpretationStatus.GENERATED, down.status, id)

            val zero = compose(listOf(id), facts(revenueQoq = "0", opQoq = "0", revenueYoy = "0", opYoy = "0"))
            assertEquals("${subject} 증감률은 0.00%입니다.", zero.text, id)
        }
    }

    @Test
    fun `영업이익 금액과 비율 틀은 음수 부호를 그대로 쓴다`() {
        val f = facts(margin = "-5.00", opKrw = -10_000L)
        val result = compose(listOf("OPERATING_PROFIT_AMOUNT", "OPERATING_MARGIN"), f)
        assertEquals("영업이익은 -10,000원입니다. 영업이익률은 -5.00%입니다.", result.text)
    }

    @Test
    fun `사실 값이 없는 틀은 생략하고 남은 틀만 쓴다`() {
        val f = facts(revenueYoy = null)
        val result = compose(listOf("REVENUE_YOY", "OPERATING_MARGIN"), f)
        assertEquals(EarningsInterpretationStatus.GENERATED, result.status)
        assertEquals("영업이익률은 10.00%입니다.", result.text)
    }

    @Test
    fun `고른 틀의 사실 값이 모두 없으면 문장을 만들지 않는다`() {
        val f = facts(revenueYoy = null)
        val result = compose(listOf("REVENUE_YOY"), f)
        assertEquals(EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH, result.status)
        assertEquals(null, result.text)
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
        )
        for (f in sets) {
            for (template in EarningsSentenceTemplate.entries) {
                val text = template.render(f) ?: continue
                assertFalse(policy.containsMatchIn(text), "${template.name}: $text")
            }
        }
    }
}
