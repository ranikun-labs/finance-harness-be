package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalRetrospective
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendRequest
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendResult
import labs.ranikun.finance.journal.application.JournalRetrospectivePort
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 잠금 없이 "읽고 판정한 뒤 바뀌지 않았을 때만 쓰기"로 만든 메모리 구현에서 공통 계약 시험을 돌린다.
 * 계약이 행 잠금에 의존하지 않아 조건부 쓰기 저장소로도 구현할 수 있음을 Docker 없이 확인한다.
 */
class InMemoryJournalRetrospectivePortContractTests : JournalRetrospectivePortContractTests() {

    private val fake = InMemoryJournalRetrospectivePort()

    override val port: JournalRetrospectivePort get() = fake

    override fun prepareStore() = fake.clear()

    override fun seedJournal(owner: IdentityUserId, journalId: UUID, revision: Long) = fake.seedJournal(owner, journalId, revision)

    override fun changeJournal(journalId: UUID, revision: Long, deleted: Boolean) = fake.changeJournal(journalId, revision, deleted)

    override fun journalRevision(journalId: UUID): Long = fake.journalRevision(journalId)

    override fun seedRetrospective(retrospective: JournalRetrospective, idempotencyKey: String) =
        fake.seedRetrospective(retrospective, idempotencyKey)
}

/** 시험용 메모리 구현. 조건부 쓰기가 지면 최신 상태로 처음부터 다시 판정한다. */
class InMemoryJournalRetrospectivePort : JournalRetrospectivePort {

    private data class Row(
        val owner: IdentityUserId,
        val revision: Long,
        val deleted: Boolean = false,
        val byKey: Map<String, JournalRetrospective> = emptyMap(),
    )

    private val rows = ConcurrentHashMap<UUID, Row>()

    fun clear() = rows.clear()

    fun seedJournal(owner: IdentityUserId, journalId: UUID, revision: Long) {
        rows[journalId] = Row(owner, revision)
    }

    fun changeJournal(journalId: UUID, revision: Long, deleted: Boolean) {
        rows.computeIfPresent(journalId) { _, row -> row.copy(revision = revision, deleted = deleted) }
    }

    fun journalRevision(journalId: UUID): Long = rows.getValue(journalId).revision

    fun seedRetrospective(retrospective: JournalRetrospective, idempotencyKey: String) {
        rows.computeIfPresent(retrospective.journalId) { _, row -> row.copy(byKey = row.byKey + (idempotencyKey to retrospective)) }
    }

    override fun append(request: JournalRetrospectiveAppendRequest): JournalRetrospectiveAppendResult {
        while (true) {
            val row = active(request.owner, request.journalId) ?: return JournalRetrospectiveAppendResult.NotFound
            row.byKey[request.idempotencyKey]?.let { previous ->
                return if (previous.content == request.content) {
                    JournalRetrospectiveAppendResult.Replayed(previous)
                } else {
                    JournalRetrospectiveAppendResult.KeyReused
                }
            }
            if (row.revision != request.content.sourceRevision) return JournalRetrospectiveAppendResult.RevisionConflict
            val created = JournalRetrospective(request.retrospectiveId, request.journalId, Instant.now(), request.content)
            if (rows.replace(request.journalId, row, row.copy(byKey = row.byKey + (request.idempotencyKey to created)))) {
                return JournalRetrospectiveAppendResult.Appended(created)
            }
        }
    }

    override fun list(owner: IdentityUserId, journalId: UUID, limit: Int): List<JournalRetrospective>? =
        active(owner, journalId)?.byKey?.values
            // 소문자 16진 문자열 순서는 부호 없는 바이트 순서와 같다.
            ?.sortedWith(compareByDescending<JournalRetrospective> { it.createdAt }.thenByDescending { it.retrospectiveId.toString() })
            ?.take(limit)

    override fun detail(owner: IdentityUserId, journalId: UUID, retrospectiveId: UUID): JournalRetrospective? =
        active(owner, journalId)?.byKey?.values?.singleOrNull { it.retrospectiveId == retrospectiveId }

    private fun active(owner: IdentityUserId, journalId: UUID): Row? =
        rows[journalId]?.takeIf { it.owner == owner && !it.deleted }
}
