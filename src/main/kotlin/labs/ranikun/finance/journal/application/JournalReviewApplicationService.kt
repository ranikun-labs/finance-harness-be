package labs.ranikun.finance.journal.application

import labs.ranikun.finance.generalanalysis.application.GeneralAnalysisExecutionInput
import labs.ranikun.finance.generalanalysis.application.GeneralAnalysisExecutionPort
import labs.ranikun.finance.generalanalysis.application.GeneralAnalysisExecutionResult
import labs.ranikun.finance.generalanalysis.application.GeneralAnalysisLens
import labs.ranikun.finance.generalanalysis.application.GeneralAnalysisPolicyGuard
import labs.ranikun.finance.generalanalysis.application.PolicyClassification
import labs.ranikun.finance.generalanalysis.domain.GeneralAnalysisCandidate
import labs.ranikun.finance.identity.application.CurrentUserPort
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

class JournalReviewUnavailableException : IllegalStateException("Journal review could not be completed.")

/**
 * Executes one selected Journal review in memory. This use case is local/test only and deliberately
 * has no review store, Journal mutation port, controller, or public response DTO.
 */
@Service
@Profile("!prod & !production & (local | test)")
class JournalReviewApplicationService(
    private val currentUserPort: CurrentUserPort,
    private val journalReadApplicationService: JournalReadApplicationService,
    private val policyGuard: GeneralAnalysisPolicyGuard,
    private val executionPort: GeneralAnalysisExecutionPort,
    private val outputValidator: JournalReviewOutputValidator,
) {
    fun review(journalId: UUID): GeneralAnalysisCandidate {
        val owner = try {
            currentUserPort.currentUserId()
        } catch (_: Exception) {
            throw JournalReviewUnavailableException()
        }

        // The existing read path scopes the selected Journal by this already-resolved owner. A
        // foreign or absent Journal follows the same not-found behavior and stops before the guard.
        val journal = journalReadApplicationService.findDetailForOwner(owner, journalId)
        val prompt = try {
            promptFor(journal)
        } catch (_: Exception) {
            throw JournalReviewUnavailableException()
        }
        val classification = try {
            policyGuard.classify(REVIEW_POLICY_INTENT)
        } catch (_: Exception) {
            throw JournalReviewUnavailableException()
        }
        if (classification != PolicyClassification.SAFE_GENERAL) {
            throw JournalReviewUnavailableException()
        }

        val requestId = UUID.randomUUID()
        val executionResult = try {
            executionPort.execute(
                GeneralAnalysisExecutionInput(
                    owner = owner,
                    requestId = requestId,
                    question = prompt,
                    checkedItemIds = emptySet(),
                    lens = GeneralAnalysisLens.JOURNAL_REVIEW,
                    resourceReferences = setOf("journal:$journalId"),
                    requireCorrelation = true,
                    requireUsage = true,
                ),
            )
        } catch (_: Exception) {
            GeneralAnalysisExecutionResult.TechnicalFailure
        }

        val candidate = (executionResult as? GeneralAnalysisExecutionResult.Success)?.candidate
            ?: throw JournalReviewUnavailableException()
        val valid = try {
            outputValidator.isValid(candidate, journal)
        } catch (_: Exception) {
            false
        }
        if (!valid) {
            throw JournalReviewUnavailableException()
        }
        // Re-resolve the principal and the owner-scoped current snapshot after execution. A
        // missing, revoked, modified, or replaced source invalidates the entire late result.
        val current = try {
            val currentOwner = currentUserPort.currentUserId()
            if (currentOwner != owner) throw JournalReviewUnavailableException()
            journalReadApplicationService.findDetailForOwner(currentOwner, journalId)
        } catch (_: Exception) {
            throw JournalReviewUnavailableException()
        }
        if (current != journal) throw JournalReviewUnavailableException()
        return renderKorean(journal)
    }

    private fun renderKorean(journal: JournalDetail): GeneralAnalysisCandidate {
        fun quoted(value: Any?): String = JOURNAL_FIELDS_MAPPER.writeValueAsString(value)
        val facts: String
        val judgment: String
        val fields: String
        val question: String
        val premise: String
        when (journal) {
            is JournalDetail.Investment -> {
                facts = "사용자 기록 인용: assetName=${quoted(journal.assetName)}, action=${quoted(journal.action)}, emotion=${quoted(journal.emotion)}."
                judgment = "사용자 판단 인용: reasoning=${quoted(journal.reasoning)}."
                fields = "assetName, action, emotion, reasoning"
                premise = "사용자 판단 인용: reasoning=${quoted(journal.reasoning)}. 이 판단이 성립하는지는 이 기록만으로 확인되지 않습니다."
                question = "당시 판단의 근거로 확인한 자료는 무엇이었나요?"
            }
            is JournalDetail.Study -> {
                facts = "사용자 기록 인용: title=${quoted(journal.title)}, openQuestions=${quoted(journal.openQuestions)}."
                judgment = "사용자 판단 인용: keyContent=${quoted(journal.keyContent)}."
                fields = "title, openQuestions, keyContent"
                premise = "사용자 판단 인용: keyContent=${quoted(journal.keyContent)}. 이 판단이 성립하는지는 이 기록만으로 확인되지 않습니다."
                question = if (journal.openQuestions.isEmpty()) "이 내용을 확인할 때 더 살펴볼 조건은 무엇인가요?" else "남은 질문을 확인할 때 더 살펴볼 조건은 무엇인가요?"
            }
        }
        val rendered = GeneralAnalysisCandidate(
            summary = facts,
            observations = listOf(judgment),
            assumptions = listOf("확인되지 않은 판단: $premise"),
            nextChecks = listOf("누락 근거: 제공된 일지에 별도로 인용된 외부 자료가 없습니다. 외부 검증은 수행하지 않았습니다.", question),
            evidenceNote = "출처: 선택 일지 ${journal.journalId}, revision ${journal.revision}, 필드 $fields; 기록 시각 ${journal.occurredLocalAt}, 시간대 ${journal.timeZone}.",
        )
        val text = listOf(rendered.summary, rendered.evidenceNote) + rendered.observations + rendered.assumptions + rendered.nextChecks
        if (text.any { it.isBlank() || it.length > 2_000 }) throw JournalReviewUnavailableException()
        return rendered
    }

    private fun promptFor(journal: JournalDetail): String {
        val fields = when (journal) {
            is JournalDetail.Investment -> linkedMapOf(
                "assetName" to journal.assetName,
                "action" to journal.action,
                "reasoning" to journal.reasoning,
                "emotion" to journal.emotion,
                "occurredLocalAt" to journal.occurredLocalAt.toString(),
                "timeZone" to journal.timeZone,
            )

            is JournalDetail.Study -> linkedMapOf(
                "title" to journal.title,
                "keyContent" to journal.keyContent,
                "openQuestions" to journal.openQuestions,
                "occurredLocalAt" to journal.occurredLocalAt.toString(),
                "timeZone" to journal.timeZone,
            )
        }
        val encodedFields = JOURNAL_FIELDS_MAPPER.writeValueAsString(fields)
        return "What facts are present in this selected Journal? Journal field values (JSON): $encodedFields"
    }

    private companion object {
        const val REVIEW_POLICY_INTENT = "What facts are present in this selected Journal?"
        val JOURNAL_FIELDS_MAPPER: JsonMapper = JsonMapper.builder().build()
    }
}
