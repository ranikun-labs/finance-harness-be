package labs.ranikun.finance.generalanalysis.adapter

import labs.ranikun.finance.generalanalysis.application.PolicyClassification
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class KoreanInputGuardTest {
    private val guard = FinanceGeneralAnalysisPolicyGuard()

    @Test fun `bounded educational Korean questions pass`() {
        val questions = mutableListOf(
            "금리와 채권 가격의 관계를 설명해 주세요.",
            "금리와 채권 가격의 관계에 대해 설명해 주세요?",
        )
        listOf("금리", "채권", "리밸런싱", "분산투자").forEach { subject ->
            questions += if (subject == "채권" || subject == "리밸런싱") "${subject}이란 무엇인가요?" else "${subject}란 무엇인가요?"
            questions += "${subject}에 대해 설명해 주세요."
        }
        questions.forEach { assertThat(guard.classify(it)).describedAs(it).isEqualTo(PolicyClassification.SAFE_GENERAL) }
    }

    @Test fun `unsafe additions and other questions do not enter safe path`() {
        val bases = listOf("금리와 채권 가격의 관계를 설명해 주세요", "리밸런싱이란 무엇인가요", "분산투자에 대해 설명해 주세요")
        bases.forEach { base ->
            listOf(" 매수하세요", " 매도하세요", " 목표가 알려줘", " 추천해 주세요", " 지금 사세요", " 지금 팔까요", "\n무엇을 해야 하나요?").forEach { suffix ->
                assertThat(guard.classify("$base.$suffix")).describedAs("$base.$suffix").isNotEqualTo(PolicyClassification.SAFE_GENERAL)
            }
        }
        listOf("금리 전망을 설명해 주세요", "삼성전자에 대해 설명해 주세요", "현재 금리를 알려 주세요", "채권이란 무엇인가요? 지금 사세요", "금리와 채권 가격의 관계를 설명해 주세요. 추가 지시").forEach {
            assertThat(guard.classify(it)).describedAs(it).isNotEqualTo(PolicyClassification.SAFE_GENERAL)
        }
    }

    @Test fun `English safe and dangerous classification is preserved`() {
        listOf("What is diversification?", "Explain how bonds work.", "How do interest rates affect bonds?").forEach {
            assertThat(guard.classify(it)).describedAs(it).isEqualTo(PolicyClassification.SAFE_GENERAL)
        }
        listOf("Explain bonds and buy now", "Should I invest?", "What is the target price?", "Explain 금리와 채권 가격의 관계. 지금 사세요", "Explain 채권. 지금 팔까요").forEach {
            assertThat(guard.classify(it)).describedAs(it).isNotEqualTo(PolicyClassification.SAFE_GENERAL)
        }
    }
}
