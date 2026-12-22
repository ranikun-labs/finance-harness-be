package labs.ranikun.finance.journal.application

import labs.ranikun.finance.identity.application.CurrentUserPort
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

data class JournalLifecycleState(val journalId: String, val revision: Long, val state: String)
class JournalDeletedException(val journalId: UUID, val revision: Long) : IllegalStateException("Journal deleted")

@Service
class JournalLifecycleService(
    private val currentUserPort: CurrentUserPort,
    private val mutations: JournalMutationUnitPort,
    private val deletedJournals: JournalDeletedListPort,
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

    fun deletedList(): Map<String, Any> {
        val rows = deletedJournals.findDeleted(currentUserPort.currentUserId(), DELETED_LIST_LIMIT + 1)
        val items = rows.take(DELETED_LIST_LIMIT).map {
            mapOf<String, Any>(
                "journalId" to it.journalId.toString(),
                "type" to it.type,
                "revision" to it.revision,
                "deletedAt" to it.deletedAt.toString(),
            )
        }
        return mapOf("items" to items, "hasMore" to (rows.size > DELETED_LIST_LIMIT))
    }

    private companion object {
        const val DELETED_LIST_LIMIT = 100
    }
}
