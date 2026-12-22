package labs.ranikun.finance.journal.application

import labs.ranikun.finance.identity.application.CurrentUserPort
import labs.ranikun.finance.identity.application.IdentityUserId
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

data class JournalLifecycleState(val journalId: String, val revision: Long, val state: String)
class JournalDeletedException(val journalId: UUID, val revision: Long) : IllegalStateException("Journal deleted")

@Service
class JournalLifecycleService(
    private val currentUserPort: CurrentUserPort,
    private val mutations: JournalMutationUnitPort,
    // 삭제 목록 조회와 생성 재생 확인(requireActiveForReplay)만 쓴다. 두 경로는 아직 포트로 옮기지 않았다.
    private val jdbc: JdbcTemplate,
) {
    @Transactional
    fun transition(id: UUID, request: Map<String, Any?>, restore: Boolean): JournalLifecycleState {
        if (request.keys != setOf("expectedRevision")) throw InvalidJournalEditException("request")
        val raw = request["expectedRevision"]
        if (raw !is Int && raw !is Long) throw InvalidJournalEditException("expectedRevision")
        val expected = (raw as Number).toLong()
        if (expected < 0 || expected > JOURNAL_MAX_REVISION) throw InvalidJournalEditException("expectedRevision")
        val owner = currentUserPort.currentUserId()
        val target = if (restore) JournalLifecycleTarget.ACTIVE else JournalLifecycleTarget.DELETED
        val revision = when (val result = mutations.transition(JournalTransitionUnitRequest(owner, id, expected, target))) {
            is JournalTransitionUnitResult.Applied -> result.revision
            is JournalTransitionUnitResult.AlreadyInState -> result.revision
            JournalTransitionUnitResult.RevisionConflict -> throw JournalRevisionConflictException()
            JournalTransitionUnitResult.NotFound -> throw JournalNotFoundException()
        }
        return JournalLifecycleState(id.toString(), revision, if (restore) "active" else "deleted")
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun requireActiveForReplay(owner: IdentityUserId, id: UUID) {
        val row = lock(owner, id)
        if (row["deleted_at"] != null) throw JournalDeletedException(id, (row["revision"] as Number).toLong())
    }

    fun deletedList(): Map<String, Any> {
        val rows = jdbc.query("SELECT id,type,revision,deleted_at FROM journals WHERE identity_user_id=? AND deleted_at IS NOT NULL ORDER BY deleted_at DESC,id DESC LIMIT 101",
            { rs, _ -> mapOf<String, Any>("journalId" to rs.getObject("id", UUID::class.java).toString(),
                "type" to rs.getString("type"), "revision" to rs.getLong("revision"),
                "deletedAt" to rs.getTimestamp("deleted_at").toInstant().toString()) }, currentUserPort.currentUserId().value)
        return mapOf("items" to rows.take(100), "hasMore" to (rows.size > 100))
    }

    private fun lock(owner: IdentityUserId, id: UUID) = jdbc.queryForList(
        "SELECT revision,deleted_at FROM journals WHERE id=? AND identity_user_id=? FOR UPDATE", id, owner.value)
        .singleOrNull() ?: throw JournalNotFoundException()
}
