package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.common.persistence.ConditionalOnPostgresStore
import labs.ranikun.finance.journal.application.JOURNAL_MAX_REVISION
import labs.ranikun.finance.journal.application.JournalEditContent
import labs.ranikun.finance.journal.application.JournalEditUnitRequest
import labs.ranikun.finance.journal.application.JournalEditUnitResult
import labs.ranikun.finance.journal.application.JournalLifecycleTarget
import labs.ranikun.finance.journal.application.JournalMutationUnitPort
import labs.ranikun.finance.journal.application.JournalTransitionUnitRequest
import labs.ranikun.finance.journal.application.JournalTransitionUnitResult
import labs.ranikun.finance.journal.domain.JournalType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * [JournalMutationUnitPort]의 PostgreSQL 구현(기준 구현). 저널 루트 행을 잠근 채 판정하고 쓴다.
 *
 * `@Repository`를 붙이지 않는다. 붙이면 Spring의 예외 변환이 [labs.ranikun.finance.journal.application.JournalEditChange]가
 * 던진 `IllegalArgumentException` 계열의 입력 검증 예외를 데이터 접근 예외로 바꿔 400 응답이 500이 된다.
 */
@Component
@ConditionalOnPostgresStore
class JdbcJournalMutationUnitAdapter(private val jdbc: JdbcTemplate) : JournalMutationUnitPort {

    @Transactional
    override fun edit(request: JournalEditUnitRequest): JournalEditUnitResult {
        val id = request.journalId
        val owner = request.owner.value
        val (storedType, revision) = jdbc.query(
            "SELECT type, revision FROM journals WHERE id = ? AND identity_user_id = ? AND deleted_at IS NULL FOR UPDATE",
            { rs, _ -> rs.getString("type") to rs.getLong("revision") },
            id, owner,
        ).singleOrNull() ?: return JournalEditUnitResult.NotFound

        val expected = request.change.expectedRevision()
        if (expected != revision || expected == JOURNAL_MAX_REVISION) return JournalEditUnitResult.RevisionConflict

        val type = JournalType.entries.firstOrNull { it.wireValue == storedType }
            ?: error("Unsupported persisted Journal type")
        val content = request.change.contentFor(type)
        // 유형이 다르면 자식 행은 그대로인데 리비전만 오르므로 쓰기 전에 막는다.
        check(content.type == type) { "Journal edit content does not match the persisted type" }
        writeContent(id, content)
        jdbc.update(
            "UPDATE journals SET revision=revision+1, updated_at=CURRENT_TIMESTAMP WHERE id=? AND identity_user_id=?",
            id, owner,
        )
        return JournalEditUnitResult.Applied(expected + 1)
    }

    @Transactional
    override fun transition(request: JournalTransitionUnitRequest): JournalTransitionUnitResult {
        val id = request.journalId
        val owner = request.owner.value
        val expected = request.expectedRevision
        val (current, deleted) = jdbc.query(
            "SELECT revision,deleted_at FROM journals WHERE id=? AND identity_user_id=? FOR UPDATE",
            { rs, _ -> rs.getLong("revision") to (rs.getTimestamp("deleted_at") != null) },
            id, owner,
        ).singleOrNull() ?: return JournalTransitionUnitResult.NotFound

        val alreadyInState = deleted == (request.target == JournalLifecycleTarget.DELETED)
        // Confirm only the observed current state on a lost-response retry; never reapply it.
        if (alreadyInState && expected < JOURNAL_MAX_REVISION && current == expected + 1) {
            return JournalTransitionUnitResult.AlreadyInState(current)
        }
        if (alreadyInState || current != expected || current == JOURNAL_MAX_REVISION) {
            return JournalTransitionUnitResult.RevisionConflict
        }
        val deletedAt = when (request.target) {
            JournalLifecycleTarget.ACTIVE -> "NULL"
            JournalLifecycleTarget.DELETED -> "CURRENT_TIMESTAMP"
        }
        jdbc.update(
            "UPDATE journals SET deleted_at=$deletedAt, revision=revision+1, updated_at=CURRENT_TIMESTAMP " +
                "WHERE id=? AND identity_user_id=?",
            id, owner,
        )
        return JournalTransitionUnitResult.Applied(current + 1)
    }

    private fun writeContent(id: UUID, content: JournalEditContent) {
        when (content) {
            is JournalEditContent.Investment -> jdbc.update(
                "UPDATE investment_journals SET asset_name=?, action=?, reasoning=?, emotion=? WHERE journal_id=?",
                content.assetName, content.action.wireValue, content.reasoning, content.emotion?.wireValue, id,
            )

            is JournalEditContent.Study -> {
                jdbc.update("UPDATE study_journals SET title=?, key_content=? WHERE journal_id=?", content.title, content.keyContent, id)
                jdbc.update("DELETE FROM study_open_questions WHERE study_journal_id=?", id)
                content.openQuestions.forEachIndexed { index, question ->
                    jdbc.update("INSERT INTO study_open_questions(study_journal_id,position,question) VALUES(?,?,?)", id, index, question)
                }
            }
        }
    }
}
