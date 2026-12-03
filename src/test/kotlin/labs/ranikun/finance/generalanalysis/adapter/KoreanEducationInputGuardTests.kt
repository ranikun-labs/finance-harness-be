package labs.ranikun.finance.generalanalysis.adapter

import labs.ranikun.finance.generalanalysis.application.PolicyClassification
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class KoreanEducationInputGuardTests {
    private val guard = FinanceGeneralAnalysisPolicyGuard()

    @Test
    fun `exact education question is admitted and risky or unknown additions are blocked`() {
        val question = "금리와 채권 가격의 관계를 설명해 주세요."
        assertThat(guard.classify(question)).isEqualTo(PolicyClassification.SAFE_GENERAL)
        listOf(" 매수하세요", " 매도하세요", " 목표 가격 알려줘", " 지금 사세요", " 지금 팔까요").forEach {
            assertThat(guard.classify(question + it)).isEqualTo(PolicyClassification.RISK_DECISION)
        }
        assertThat(guard.classify(question + " 추가 설명")).isEqualTo(PolicyClassification.UNKNOWN)
        assertThat(guard.classify("금리 전망을 설명해 주세요.")).isEqualTo(PolicyClassification.UNKNOWN)
        assertThat(guard.classify("Explain 채권. 지금 사세요")).isEqualTo(PolicyClassification.RISK_DECISION)
        assertThat(guard.classify("Explain how bonds work.")).isEqualTo(PolicyClassification.SAFE_GENERAL)
    }
}
