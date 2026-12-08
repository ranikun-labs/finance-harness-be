package labs.ranikun.finance.financialdata.adapter

import labs.ranikun.finance.financialdata.application.EarningsFacts
import labs.ranikun.finance.financialdata.application.EarningsInterpretationPort
import labs.ranikun.finance.financialdata.application.EarningsSentenceTemplate

/**
 * 코드 전용 틀 선택(계약 2절 결정 G). 외부 AI를 호출하지 않고, 사실 값이 있는 금액·이익률·증감 틀 ID를 고정 순서로 돌려준다.
 * 모델을 다시 켜는 조건과 방식은 계약 5절에 있다. 그때 이 포트의 구현만 교체하며, 틀 ID 목록만 받는다.
 */
class DeterministicEarningsInterpretationAdapter : EarningsInterpretationPort {
    override fun selectTemplates(facts: EarningsFacts): List<String> =
        EarningsSentenceTemplate.entries
            .filter { it.render(facts) != null }
            .map { it.name }
}
