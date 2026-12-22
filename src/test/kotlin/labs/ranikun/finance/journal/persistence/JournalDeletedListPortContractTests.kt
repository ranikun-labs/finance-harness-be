package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalDeletedListPort
import labs.ranikun.finance.journal.application.JournalDeletedRecord
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * [JournalDeletedListPort] 공통 계약 시험(TCK). 저장소가 달라도 같은 규칙을 통과해야 한다.
 * 구현별 차이(초기화, 준비 데이터, 복구)만 하위 클래스가 채운다.
 */
abstract class JournalDeletedListPortContractTests {

    protected abstract val port: JournalDeletedListPort

    /** 구현별 저장소를 비운다. 매 시험 전에 호출된다. */
    protected abstract fun prepareStore()

    protected abstract fun seedDeleted(owner: IdentityUserId, record: JournalDeletedRecord)

    protected abstract fun seedActive(owner: IdentityUserId, journalId: UUID)

    /** 삭제된 저널을 복구한다. */
    protected abstract fun restore(owner: IdentityUserId, record: JournalDeletedRecord)

    /** 활성 저널을 삭제한다. 삭제 시각은 구현이 정한다. */
    protected abstract fun delete(owner: IdentityUserId, journalId: UUID, expectedRevision: Long)

    private val owner = IdentityUserId("tck-user-a")
    private val stranger = IdentityUserId("tck-user-b")
    private val base = Instant.parse("2026-08-12T05:30:00.123456Z")

    @BeforeEach
    fun setUpStore() {
        prepareStore()
    }

    @Test
    fun returnsStoredFieldsNewestDeletionFirstWithMicrosecondOrder() {
        val oldest = JournalDeletedRecord(id(3), "study", 1, base)
        val middle = JournalDeletedRecord(id(1), "investment", 7, base.plusNanos(1_000))
        val newest = JournalDeletedRecord(id(2), "study", 9007199254740991L, base.plusNanos(2_000))
        listOf(middle, oldest, newest).forEach { seedDeleted(owner, it) }

        assertThat(port.findDeleted(owner, 10)).containsExactly(newest, middle, oldest)
    }

    @Test
    fun sameDeletionTimeIsOrderedByUnsignedIdDescendingEvenAcrossTheLimit() {
        // 최상위 비트가 1인 ID를 섞어 부호 있는 비교(UUID.compareTo)로 구현하면 실패하게 한다.
        val ordered = listOf(
            "f190e8f0-8a00-7000-8000-000000000001",
            "8190e8f0-8a00-7000-8000-000000000001",
            "7190e8f0-8a00-7000-b000-000000000001",
            "7190e8f0-8a00-7000-8000-000000000001",
            "0190e8f0-8a00-7000-8000-000000000001",
        ).map { JournalDeletedRecord(UUID.fromString(it), "study", 1, base) }
        listOf(2, 0, 4, 1, 3).forEach { seedDeleted(owner, ordered[it]) }

        assertThat(port.findDeleted(owner, 5)).isEqualTo(ordered)
        assertThat(port.findDeleted(owner, 3)).isEqualTo(ordered.take(3))
    }

    @Test
    fun returnsAtMostTheRequestedCountAroundThePageBoundary() {
        val records = (0L..101L).map { JournalDeletedRecord(id(it), "study", 1, base.plusSeconds(it)) }
        val newestFirst = records.reversed()

        records.take(100).forEach { seedDeleted(owner, it) }
        assertThat(port.findDeleted(owner, 101)).isEqualTo(newestFirst.drop(2))

        seedDeleted(owner, records[100])
        assertThat(port.findDeleted(owner, 101)).isEqualTo(newestFirst.drop(1))

        seedDeleted(owner, records[101])
        assertThat(port.findDeleted(owner, 101)).isEqualTo(newestFirst.take(101))
    }

    @Test
    fun excludesForeignJournalsWithoutLettingThemConsumeTheLimit() {
        val own = JournalDeletedRecord(id(1), "study", 1, base)
        val foreign = JournalDeletedRecord(id(2), "study", 1, base.plusSeconds(1))
        seedDeleted(owner, own)
        seedDeleted(stranger, foreign)

        assertThat(port.findDeleted(owner, 1)).containsExactly(own)
        assertThat(port.findDeleted(stranger, 1)).containsExactly(foreign)
        assertThat(port.findDeleted(IdentityUserId("tck-user-c"), 1)).isEmpty()
    }

    @Test
    fun excludesActiveAndRestoredJournals() {
        val kept = JournalDeletedRecord(id(1), "study", 1, base)
        val restored = JournalDeletedRecord(id(2), "study", 1, base.plusSeconds(1))
        seedDeleted(owner, kept)
        seedDeleted(owner, restored)
        seedActive(owner, id(3))
        assertThat(port.findDeleted(owner, 10)).containsExactly(restored, kept)

        restore(owner, restored)

        assertThat(port.findDeleted(owner, 10)).containsExactly(kept)
    }

    @Test
    fun deletingAgainAfterRestoreListsTheJournalOnceWithItsCurrentRevision() {
        seedActive(owner, id(1))

        delete(owner, id(1), 0)
        val first = port.findDeleted(owner, 10).single()
        assertThat(first.journalId).isEqualTo(id(1))
        assertThat(first.type).isEqualTo("study")
        assertThat(first.revision).isEqualTo(1)
        restore(owner, first)
        assertThat(port.findDeleted(owner, 10)).isEmpty()
        delete(owner, id(1), 2)

        val second = port.findDeleted(owner, 10).single()
        assertThat(second.revision).isEqualTo(3)
        assertThat(second.deletedAt).isAfterOrEqualTo(first.deletedAt)
        assertThat(port.findDeleted(stranger, 10)).isEmpty()
    }

    private fun id(sequence: Long) = UUID(0x0190e8f08a007000, Long.MIN_VALUE + sequence)
}
