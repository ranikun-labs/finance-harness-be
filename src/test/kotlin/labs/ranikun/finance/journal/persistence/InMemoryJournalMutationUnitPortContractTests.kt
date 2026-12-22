package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JOURNAL_MAX_REVISION
import labs.ranikun.finance.journal.application.JournalEditContent
import labs.ranikun.finance.journal.application.JournalEditUnitRequest
import labs.ranikun.finance.journal.application.JournalEditUnitResult
import labs.ranikun.finance.journal.application.JournalLifecycleTarget
import labs.ranikun.finance.journal.application.JournalMutationUnitPort
import labs.ranikun.finance.journal.application.JournalTransitionUnitRequest
import labs.ranikun.finance.journal.application.JournalTransitionUnitResult
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 잠금 없이 "읽고 판정한 뒤 바뀌지 않았을 때만 쓰기"로 만든 메모리 구현에서 공통 계약 시험을 돌린다.
 * 계약이 행 잠금에 의존하지 않아 조건부 쓰기 저장소로도 구현할 수 있음을 Docker 없이 확인한다.
 */
class InMemoryJournalMutationUnitPortContractTests : JournalMutationUnitPortContractTests() {

    private val fake = InMemoryJournalMutationUnitPort()

    override val port: JournalMutationUnitPort get() = fake

    override fun prepareStore() = fake.clear()

    override fun seed(owner: IdentityUserId, journalId: UUID, content: JournalEditContent, revision: Long) =
        fake.seed(owner, journalId, StoredJournal(revision, false, content))

    override fun stored(journalId: UUID): StoredJournal = fake.stored(journalId)

    override fun whileFinalWriteFails(block: () -> Unit) {
        fake.failWrites = true
        try {
            block()
        } finally {
            fake.failWrites = false
        }
    }
}

/** 시험용 메모리 구현. 조건부 쓰기가 지면 최신 상태로 처음부터 다시 판정한다. */
class InMemoryJournalMutationUnitPort : JournalMutationUnitPort {

    private data class Row(val owner: IdentityUserId, val journal: StoredJournal)

    private val rows = ConcurrentHashMap<UUID, Row>()

    @Volatile
    var failWrites = false

    fun clear() = rows.clear()

    fun seed(owner: IdentityUserId, journalId: UUID, journal: StoredJournal) {
        rows[journalId] = Row(owner, journal)
    }

    fun stored(journalId: UUID): StoredJournal = rows.getValue(journalId).journal

    override fun edit(request: JournalEditUnitRequest): JournalEditUnitResult {
        while (true) {
            val row = owned(request.owner, request.journalId)?.takeUnless { it.journal.deleted }
                ?: return JournalEditUnitResult.NotFound
            val current = row.journal
            val expected = request.change.expectedRevision()
            if (expected != current.revision || expected == JOURNAL_MAX_REVISION) return JournalEditUnitResult.RevisionConflict
            val content = request.change.contentFor(current.content.type)
            check(content.type == current.content.type) { "Journal edit content does not match the persisted type" }
            if (write(request.journalId, row, current.copy(revision = expected + 1, content = content))) {
                return JournalEditUnitResult.Applied(expected + 1)
            }
        }
    }

    override fun transition(request: JournalTransitionUnitRequest): JournalTransitionUnitResult {
        val expected = request.expectedRevision
        val delete = request.target == JournalLifecycleTarget.DELETED
        while (true) {
            val row = owned(request.owner, request.journalId) ?: return JournalTransitionUnitResult.NotFound
            val current = row.journal
            if (current.deleted == delete) {
                return if (expected < JOURNAL_MAX_REVISION && current.revision == expected + 1) {
                    JournalTransitionUnitResult.AlreadyInState(current.revision)
                } else {
                    JournalTransitionUnitResult.RevisionConflict
                }
            }
            if (current.revision != expected || expected == JOURNAL_MAX_REVISION) return JournalTransitionUnitResult.RevisionConflict
            if (write(request.journalId, row, current.copy(revision = expected + 1, deleted = delete))) {
                return JournalTransitionUnitResult.Applied(expected + 1)
            }
        }
    }

    private fun owned(owner: IdentityUserId, journalId: UUID): Row? = rows[journalId]?.takeIf { it.owner == owner }

    private fun write(journalId: UUID, observed: Row, next: StoredJournal): Boolean {
        check(!failWrites) { "injected write failure" }
        return rows.replace(journalId, observed, observed.copy(journal = next))
    }
}
