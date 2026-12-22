package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalDeletedListPort
import labs.ranikun.finance.journal.application.JournalDeletedRecord
import java.time.Instant
import java.util.UUID

/** 메모리 구현에서 공통 계약 시험을 돌린다. 계약이 SQL에 의존하지 않음을 Docker 없이 확인한다. */
class InMemoryJournalDeletedListPortContractTests : JournalDeletedListPortContractTests() {

    private val fake = InMemoryJournalDeletedListPort()

    override val port: JournalDeletedListPort get() = fake

    override fun prepareStore() = fake.clear()

    override fun seedDeleted(owner: IdentityUserId, record: JournalDeletedRecord) = fake.put(owner, record)

    override fun seedActive(owner: IdentityUserId, journalId: UUID) = fake.putActive(owner, journalId)

    override fun restore(owner: IdentityUserId, record: JournalDeletedRecord) = fake.putActive(owner, record.journalId)

    override fun delete(owner: IdentityUserId, journalId: UUID, expectedRevision: Long) =
        fake.put(owner, JournalDeletedRecord(journalId, "study", expectedRevision + 1, Instant.now()))
}

/** 시험용 메모리 구현. 활성 저널은 삭제 정보 없이 보관한다. */
class InMemoryJournalDeletedListPort : JournalDeletedListPort {

    private data class Row(val owner: IdentityUserId, val deleted: JournalDeletedRecord?)

    private val rows = mutableMapOf<UUID, Row>()

    fun clear() = rows.clear()

    fun put(owner: IdentityUserId, record: JournalDeletedRecord) {
        rows[record.journalId] = Row(owner, record)
    }

    fun putActive(owner: IdentityUserId, journalId: UUID) {
        rows[journalId] = Row(owner, null)
    }

    // UUID.compareTo는 부호 있는 비교라 쓰지 않는다. 고정폭 16진 문자열 순서가 부호 없는 바이트 순서와 같다.
    override fun findDeleted(owner: IdentityUserId, limitPlusOne: Int): List<JournalDeletedRecord> =
        rows.values.filter { it.owner == owner }.mapNotNull { it.deleted }
            .sortedWith(compareByDescending<JournalDeletedRecord> { it.deletedAt }.thenByDescending { it.journalId.toString() })
            .take(limitPlusOne)
}
