package labs.ranikun.finance.financialdata.adapter

import labs.ranikun.finance.financialdata.application.EarningsFacts
import labs.ranikun.finance.financialdata.application.EarningsInterpretationPort
import labs.ranikun.finance.financialdata.application.EarningsSentenceTemplate

/**
 * 가짜 해석 모델(1단계). 외부 AI를 호출하지 않고, 사실 값이 있는 문장 틀 ID를 고정 순서로 고른다.
 * 실제 Shared AI 연결(2단계)은 키·비용 한도 준비 후 이 포트의 구현만 교체한다(틀 ID 목록만 출력).
 */
class DeterministicEarningsInterpretationAdapter : EarningsInterpretationPort {
    override fun selectTemplates(facts: EarningsFacts): List<String> =
        EarningsSentenceTemplate.entries
            .filter { it.render(facts) != null }
            .map { it.name }
}
