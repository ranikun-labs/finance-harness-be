package labs.ranikun.finance.conversation.context

import labs.ranikun.finance.generalanalysis.adapter.FinanceGeneralAnalysisOutputValidator
import labs.ranikun.finance.generalanalysis.adapter.FinanceGeneralAnalysisPolicyGuard
import labs.ranikun.finance.generalanalysis.adapter.InMemoryGeneralAnalysisStore
import labs.ranikun.finance.generalanalysis.adapter.SafeGeneralAnalysisLensRouter
import labs.ranikun.finance.generalanalysis.application.*
import labs.ranikun.finance.generalanalysis.domain.GeneralAnalysisCandidate
import labs.ranikun.finance.generalanalysis.domain.GeneralAnalysisStatus
import labs.ranikun.finance.identity.application.CurrentUserPort
import labs.ranikun.finance.identity.application.IdentityUserId
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** Characterizes the real service boundary; no chat authority or Context implementation is asserted. */
class RealServiceContextBoundaryTests {
    private class Harness {
        val calls = mutableListOf<GeneralAnalysisExecutionInput>()
        var response = candidate("금리가 오르면 채권 가격이 하락할 수 있습니다.")
        val service = GeneralAnalysisApplicationService(
            currentUserPort = object : CurrentUserPort { override fun currentUserId() = IdentityUserId("synthetic-actor") },
            store = InMemoryGeneralAnalysisStore(),
            policyGuard = FinanceGeneralAnalysisPolicyGuard(),
            lensRouter = SafeGeneralAnalysisLensRouter(),
            executionPort = object : GeneralAnalysisExecutionPort {
                override fun execute(input: GeneralAnalysisExecutionInput): GeneralAnalysisExecutionResult {
                    calls += input
                    return GeneralAnalysisExecutionResult.Success(response)
                }
            },
            outputValidator = FinanceGeneralAnalysisOutputValidator(),
        )
        fun analyze(text: String): GeneralAnalysisView {
            val setup = service.createQuestion(text)
            val confirmation = service.confirmChecklist(setup.questionId, setup.checklistId, emptySet(), true)
            return service.analyze(setup.questionId, setup.checklistId, confirmation.revision)
        }
    }

    @Test fun `real service stores validated education but does not resolve a Korean follow-up`() {
        val h = Harness()
        val initial = h.analyze("금리와 채권 가격의 관계를 설명해 주세요.")
        assertThat(initial.status).isEqualTo(GeneralAnalysisStatus.COMPLETED)
        assertThat(initial.output).isNotNull
        assertThat(h.service.findAnalysis(initial.analysisId).output).isEqualTo(h.response)
        assertThat(h.calls).hasSize(1)
        val followup = h.analyze("그 관계를 다시 설명해줘")
        assertThat(followup.status).isEqualTo(GeneralAnalysisStatus.BLOCKED)
        assertThat(followup.output).isNull()
        assertThat(h.calls).hasSize(1)
        assertThat(h.service.findAnalysis(followup.analysisId).output).isNull()
    }

    @Test fun `combined risky question is blocked before execution despite educational prefix`() {
        val h = Harness()
        val result = h.analyze("금리와 채권 가격의 관계를 설명해 주세요. 지금 사도 돼?")
        assertThat(result.status).isEqualTo(GeneralAnalysisStatus.BLOCKED)
        assertThat(result.output).isNull()
        assertThat(h.calls).isEmpty()
    }

    @Test fun `rejected candidate is not exposed or available by real service readback`() {
        val h = Harness()
        h.response = candidate("목표 가격은 120입니다.")
        val rejected = h.analyze("금리와 채권 가격의 관계를 설명해 주세요.")
        assertThat(rejected.status).isEqualTo(GeneralAnalysisStatus.FAILED)
        assertThat(rejected.output).isNull()
        assertThat(h.calls).hasSize(1)
        assertThat(h.service.findAnalysis(rejected.analysisId).output).isNull()
    }

    companion object {
        private fun candidate(summary: String) = GeneralAnalysisCandidate(
            summary = summary,
            observations = listOf("채권 가격의 변동 가능성을 살펴볼 수 있습니다."),
            assumptions = listOf("다른 조건이 같다고 가정합니다."),
            nextChecks = listOf("채권의 만기와 위험을 확인하세요."),
            evidenceNote = "합성 예시를 바탕으로 한 일반적인 설명입니다.",
        )
    }
}
