package labs.ranikun.finance.financialdata

import labs.ranikun.finance.financialdata.adapter.DeterministicEarningsInterpretationAdapter
import labs.ranikun.finance.financialdata.application.EarningsFacts
import labs.ranikun.finance.financialdata.application.EarningsInterpretationGuard
import labs.ranikun.finance.financialdata.application.EarningsInterpretationStatus
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.FsBasis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * RPL-315 반례 테스트. 실패 시 상태는 OMITTED_NUMERIC_MISMATCH / OMITTED_POLICY_VIOLATION 중 하나여야 한다.
 * 합성 값만 쓴다(실제 기업 아님).
 */
class EarningsInterpretationGuardTests {

    private fun facts(
        revenueYoy: String? = "10.00",
        opYoy: String? = "37.50",
    ) = EarningsFacts(
        stockCode = DartEarningsFixtures.STOCK_CODE,
        bsnsYear = 2025,
        period = DartReportPeriod.Q3,
        basis = FsBasis.CONSOLIDATED,
        revenueKrw = 1_100_000L,
        operatingProfitKrw = 110_000L,
        operatingMarginPct = BigDecimal("10.00"),
        revenueQoqPct = BigDecimal("10.00"),
        operatingProfitQoqPct = BigDecimal("10.00"),
        revenueYoyPct = revenueYoy?.let(::BigDecimal),
        operatingProfitYoyPct = opYoy?.let(::BigDecimal),
        receiptNo = DartEarningsFixtures.RCEPT_NO,
        originalUrl = null,
    )

    private fun verdict(text: String, f: EarningsFacts = facts()) = EarningsInterpretationGuard.verdict(text, f)

    private val mismatch = EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH
    private val policy = EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION

    @Test
    fun `가짜 모델의 정상 문장은 계속 통과한다`() {
        val f = facts()
        val text = DeterministicEarningsInterpretationAdapter().interpret(f)
        assertEquals(EarningsInterpretationStatus.GENERATED, EarningsInterpretationGuard.verdict(text, f), text)
    }

    @Test
    fun `부호가 빠진 증감률은 버린다(-5_00 을 5_00 증가로 쓴 경우)`() {
        val f = facts(revenueYoy = "-5.00")
        assertEquals(mismatch, verdict("전년 동기 대비 매출액 증감률은 5.00%입니다.", f))
        assertEquals(mismatch, verdict("전년 동기 대비 매출액은 5.00% 증가했습니다.", f))
    }

    @Test
    fun `음수 증감률에 증가 방향어를 붙이면 버린다`() {
        val f = facts(revenueYoy = "-5.00")
        assertEquals(mismatch, verdict("전년 동기 대비 매출액 증감률은 -5.00%로 증가했습니다.", f))
    }

    @Test
    fun `양수 증감률에 감소 방향어를 붙이면 버린다`() {
        assertEquals(mismatch, verdict("전년 동기 대비 매출액 증감률은 10.00% 감소했습니다."))
    }

    @Test
    fun `정상 부호와 방향은 통과한다`() {
        val f = facts(revenueYoy = "-5.00")
        assertEquals(
            EarningsInterpretationStatus.GENERATED,
            verdict("전년 동기 대비 매출액 증감률은 -5.00%이며 감소했습니다.", f),
        )
    }

    @Test
    fun `render 라벨의 3개월과 12개월 숫자는 근거가 아니다`() {
        assertEquals(mismatch, verdict("영업이익률은 10.00%입니다. 분기 3개월 기준입니다."))
        assertEquals(mismatch, verdict("영업이익률은 10.00%입니다. 값 범위는 12개월입니다."))
    }

    @Test
    fun `URL 안의 숫자는 허용되지 않는다`() {
        assertEquals(
            mismatch,
            verdict("영업이익률은 10.00%입니다. 출처는 https://dart.fss.or.kr/dsaf001/main.do 입니다."),
        )
    }

    @Test
    fun `종목코드 숫자는 허용되지 않는다`() {
        assertEquals(mismatch, verdict("종목 900001의 영업이익률은 10.00%입니다."))
    }

    @Test
    fun `전각 숫자는 거부한다`() {
        assertEquals(mismatch, verdict("영업이익률은 １０.００%입니다."))
    }

    @Test
    fun `매출 값을 영업이익 자리에 쓰면 버린다(항목 바꿔치기)`() {
        assertEquals(mismatch, verdict("영업이익은 1,100,000원, 매출액은 110,000원입니다."))
    }

    @Test
    fun `유니코드 마이너스와 △ 표기는 거부한다`() {
        val f = facts(revenueYoy = "-5.00")
        assertEquals(mismatch, verdict("전년 동기 대비 매출액 증감률은 −5.00%입니다.", f))
        assertEquals(mismatch, verdict("전년 동기 대비 매출액 증감률은 △5.00%입니다.", f))
    }

    @Test
    fun `한글 수사 금액은 거부한다`() {
        assertEquals(mismatch, verdict("매출액은 백십만원입니다."))
    }

    @Test
    fun `투자 권유와 전망 표현은 정책 위반이다`() {
        assertEquals(policy, verdict("영업이익률이 높아 투자를 고려하세요."))
        assertEquals(policy, verdict("주가 전망이 밝습니다."))
        assertEquals(policy, verdict("저평가 구간으로 보입니다."))
        assertEquals(policy, verdict("비중을 늘리는 것이 좋습니다."))
        assertEquals(policy, verdict("주가가 오를 것으로 보입니다."))
    }

    @Test
    fun `보고서 기간 라벨은 허용한다`() {
        assertEquals(
            EarningsInterpretationStatus.GENERATED,
            verdict("2025년 3분기 기준 매출액은 1,100,000원입니다."),
        )
    }

    @Test
    fun `A 매출 증가인데 감소라고 쓰면 버린다`() {
        assertEquals(mismatch, verdict("전년 동기 대비 매출액은 감소했습니다."))
    }

    @Test
    fun `K 영업이익 감소인데 크게 늘었다고 쓰면 버린다`() {
        assertEquals(mismatch, verdict("영업이익이 크게 늘었습니다.", facts(opYoy = "-5.00")))
    }

    @Test
    fun `B 증감률 37_50 을 줄었다고 쓰면 버린다`() {
        assertEquals(mismatch, verdict("전년 동기 대비 영업이익 증감률은 37.50%로 줄었습니다."))
    }

    @Test
    fun `L 양의 증감률을 역성장이라고 쓰면 버린다`() {
        assertEquals(mismatch, verdict("전년 동기 대비 매출액 증감률은 10.00%로 역성장했습니다."))
    }

    @Test
    fun `C 음의 증감률을 급증이라고 쓰면 버린다`() {
        assertEquals(mismatch, verdict("전년 동기 대비 매출액 증감률은 -5.00%로 급증했습니다.", facts(revenueYoy = "-5.00")))
    }

    @Test
    fun `F 음의 증감률 매출을 전년 대비 증가라고 쓰면 버린다`() {
        assertEquals(
            mismatch,
            verdict("매출액은 1,100,000원으로 전년 동기 대비 증가했습니다.", facts(revenueYoy = "-5.00")),
        )
    }

    @Test
    fun `I 금액만 있고 방향 표현이 있으면 버린다`() {
        assertEquals(mismatch, verdict("영업이익은 110,000원으로 감소했습니다."))
    }

    @Test
    fun `D 매출총이익을 매출액 값으로 쓰면 버린다`() {
        assertEquals(mismatch, verdict("매출총이익은 1,100,000원입니다."))
    }

    @Test
    fun `M 매출원가를 매출액 값으로 쓰면 버린다`() {
        assertEquals(mismatch, verdict("매출원가는 1,100,000원입니다."))
    }

    @Test
    fun `E 직전 분기 값을 전년 동기 기간어와 함께 쓰면 버린다`() {
        assertEquals(
            mismatch,
            verdict("매출액 증감률은 10.00%(전년 동기 대비)입니다.", facts(revenueYoy = "-5.00")),
        )
    }

    @Test
    fun `기간을 특정할 수 없고 두 기간 값이 다르면 버린다`() {
        assertEquals(mismatch, verdict("매출액 증감률은 10.00%입니다.", facts(revenueYoy = "-5.00")))
    }

    @Test
    fun `H 달러 단위 금액은 버린다`() {
        assertEquals(mismatch, verdict("매출액은 1,100,000달러입니다."))
    }

    @Test
    fun `P 비율에 원 단위를 붙이면 버린다`() {
        assertEquals(mismatch, verdict("영업이익률은 10.00원입니다."))
    }

    @Test
    fun `G 금액 뒤 퍼센트 단위의 연도 숫자는 버린다`() {
        assertEquals(mismatch, verdict("영업이익은 110,000원이며 2025% 늘었다."))
    }

    @Test
    fun `가짜 모델 정상 문장과 방향 일치 문장은 통과한다`() {
        assertEquals(
            EarningsInterpretationStatus.GENERATED,
            verdict("전년 동기 대비 매출액 증감률은 10.00%입니다."),
        )
        assertEquals(
            EarningsInterpretationStatus.GENERATED,
            verdict("매출액 증감률은 10.00%(직전 분기 대비)입니다."),
        )
        assertEquals(
            EarningsInterpretationStatus.GENERATED,
            verdict("전년 동기 대비 영업이익 증감률은 37.50%로 늘었습니다."),
        )
        assertEquals(
            EarningsInterpretationStatus.GENERATED,
            verdict("영업이익은 110,000원입니다."),
        )
    }
}
