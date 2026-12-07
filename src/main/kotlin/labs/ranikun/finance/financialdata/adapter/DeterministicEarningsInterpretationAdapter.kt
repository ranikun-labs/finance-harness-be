package labs.ranikun.finance.financialdata.adapter

import labs.ranikun.finance.financialdata.application.EarningsFacts
import labs.ranikun.finance.financialdata.application.EarningsInterpretationPort
import labs.ranikun.finance.financialdata.application.formatKrw
import labs.ranikun.finance.financialdata.application.formatPct

/**
 * 가짜 해석 모델(1단계). 외부 AI를 호출하지 않고 입력 수치를 문장으로 풀어 쓴다.
 * 실제 Shared AI 연결(2단계)은 키·비용 한도 준비 후 이 포트의 구현만 교체한다.
 */
class DeterministicEarningsInterpretationAdapter : EarningsInterpretationPort {
    override fun interpret(facts: EarningsFacts): String = buildString {
        append("${facts.bsnsYear}년 ${facts.periodLabel()} 기준 매출액은 ${formatKrw(facts.revenueKrw)}, ")
        append("영업이익은 ${formatKrw(facts.operatingProfitKrw)}입니다.")
        facts.operatingMarginPct?.let { append(" 영업이익률은 ${formatPct(it)}입니다.") }
        if (facts.revenueQoqPct != null && facts.operatingProfitQoqPct != null) {
            append(
                " 직전 분기 대비 매출액 증감률은 ${formatPct(facts.revenueQoqPct)}, " +
                    "영업이익 증감률은 ${formatPct(facts.operatingProfitQoqPct)}입니다.",
            )
        }
        if (facts.revenueYoyPct != null && facts.operatingProfitYoyPct != null) {
            append(
                " 전년 동기 대비 매출액 증감률은 ${formatPct(facts.revenueYoyPct)}, " +
                    "영업이익 증감률은 ${formatPct(facts.operatingProfitYoyPct)}입니다.",
            )
        }
        facts.receiptNo?.let { append(" 출처는 DART 정기보고서(접수번호 $it)입니다.") }
    }
}
