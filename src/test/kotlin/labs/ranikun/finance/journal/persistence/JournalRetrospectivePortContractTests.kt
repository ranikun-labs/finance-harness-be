package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalRetrospective
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendRequest
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendResult
import labs.ranikun.finance.journal.application.JournalRetrospectivePort
import labs.ranikun.finance.journal.application.RetrospectiveContent
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [JournalRetrospectivePort] 공통 계약 시험(TCK). 저장소가 달라도 같은 규칙을 통과해야 한다.
 * 구현별 차이(초기화, 준비 데이터, 저널 상태 변경)만 하위 클래스가 채운다.
 */
abstract class JournalRetrospectivePortContractTests {

    protected abstract val port: JournalRetrospectivePort

    /** 구현별 저장소를 비운다. 매 시험 전에 호출된다. */
    protected abstract fun prepareStore()

    /** 활성 저널을 주어진 리비전으로 직접 넣는다. */
    protected abstract fun seedJournal(owner: IdentityUserId, journalId: UUID, revision: Long)

    /** 저널의 리비전과 삭제 여부를 직접 바꾼다. */
    protected abstract fun changeJournal(journalId: UUID, revision: Long, deleted: Boolean)

    /** 저널의 현재 리비전을 직접 읽는다. */
    protected abstract fun journalRevision(journalId: UUID): Long

    /** 생성 시각과 ID를 지정해 회고를 직접 넣는다. */
    protected abstract fun seedRetrospective(retrospective: JournalRetrospective, idempotencyKey: String)

    private val owner = IdentityUserId("tck-user-a")
    private val stranger = IdentityUserId("tck-user-b")
    private val id = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e1")
    private val otherId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e2")
    private val full = RetrospectiveContent(0, "돌아본 내용", "관찰", "판단", "다음 확인")

    @BeforeEach
    fun setUpStore() {
        prepareStore()
    }

    @Test
    fun appendStoresEveryFieldAndLeavesTheJournalRevisionUnchanged() {
        seedJournal(owner, id, 3)
        val content = full.copy(sourceRevision = 3)
        val retrospectiveId = UUID.randomUUID()

        val appended = appended(append("k", content, retrospectiveId = retrospectiveId))

        assertThat(appended.retrospectiveId).isEqualTo(retrospectiveId)
        assertThat(appended.journalId).isEqualTo(id)
        assertThat(appended.content).isEqualTo(content)
        assertThat(port.detail(owner, id, retrospectiveId)).isEqualTo(appended)
        assertThat(port.list(owner, id, 10)).containsExactly(appended)
        assertThat(journalRevision(id)).isEqualTo(3)
    }

    @Test
    fun appendKeepsAbsentOptionalFieldsNull() {
        seedJournal(owner, id, 0)
        val content = RetrospectiveContent(0, "본문만", null, null, null)

        val appended = appended(append("k", content))

        assertThat(port.detail(owner, id, appended.retrospectiveId)?.content).isEqualTo(content)
    }

    @Test
    fun sameKeyAndContentReplaysTheFirstRecordEvenAfterTheJournalChanged() {
        seedJournal(owner, id, 0)
        val first = appended(append("k", full))
        changeJournal(id, revision = 1, deleted = false)

        assertThat(append("k", full)).isEqualTo(JournalRetrospectiveAppendResult.Replayed(first))

        assertThat(port.list(owner, id, 10)).containsExactly(first)
    }

    @Test
    fun sameKeyWithDifferentContentIsKeyReusedBeforeRevisionConflict() {
        seedJournal(owner, id, 0)
        val first = appended(append("k", full))
        changeJournal(id, revision = 1, deleted = false)

        for (different in listOf(full.copy(body = "다름"), full.copy(nextCheck = null), full.copy(sourceRevision = 1))) {
            assertThat(append("k", different)).isEqualTo(JournalRetrospectiveAppendResult.KeyReused)
        }

        assertThat(port.list(owner, id, 10)).containsExactly(first)
    }

    @Test
    fun differentRevisionConflictsWithoutWritingOrConsumingTheKey() {
        seedJournal(owner, id, 2)

        for (revision in listOf(1L, 3L)) {
            assertThat(append("k", full.copy(sourceRevision = revision)))
                .isEqualTo(JournalRetrospectiveAppendResult.RevisionConflict)
        }

        assertThat(port.list(owner, id, 10)).isEmpty()
        appended(append("k", full.copy(sourceRevision = 2)))
    }

    @Test
    fun idempotencyKeyIsScopedToOneJournal() {
        seedJournal(owner, id, 0)
        seedJournal(owner, otherId, 0)

        val first = appended(append("k", full))
        val second = appended(append("k", full, journalId = otherId))

        assertThat(port.list(owner, id, 10)).containsExactly(first)
        assertThat(port.list(owner, otherId, 10)).containsExactly(second)
        assertThat(port.detail(owner, otherId, first.retrospectiveId)).isNull()
    }

    @Test
    fun missingAndForeignJournalsAreNotFoundForEveryOperation() {
        seedJournal(owner, id, 0)
        val first = appended(append("k", full))

        for ((user, journalId) in listOf(stranger to id, owner to UUID.randomUUID())) {
            assertThat(append("k", full, user, journalId)).isEqualTo(JournalRetrospectiveAppendResult.NotFound)
            assertThat(append("new", full, user, journalId)).isEqualTo(JournalRetrospectiveAppendResult.NotFound)
            assertThat(port.list(user, journalId, 10)).isNull()
            assertThat(port.detail(user, journalId, first.retrospectiveId)).isNull()
        }

        assertThat(port.list(owner, id, 10)).containsExactly(first)
    }

    @Test
    fun deletedJournalHidesRetrospectivesIncludingReplayUntilRestored() {
        seedJournal(owner, id, 0)
        val first = appended(append("k", full))
        changeJournal(id, revision = 1, deleted = true)

        assertThat(append("k", full)).isEqualTo(JournalRetrospectiveAppendResult.NotFound)
        assertThat(append("new", full.copy(sourceRevision = 1))).isEqualTo(JournalRetrospectiveAppendResult.NotFound)
        assertThat(port.list(owner, id, 10)).isNull()
        assertThat(port.detail(owner, id, first.retrospectiveId)).isNull()

        changeJournal(id, revision = 2, deleted = false)
        assertThat(port.list(owner, id, 10)).containsExactly(first)
        assertThat(append("k", full)).isEqualTo(JournalRetrospectiveAppendResult.Replayed(first))
    }

    @Test
    fun emptyJournalListsNothingAndUnknownRetrospectiveIsNull() {
        seedJournal(owner, id, 0)

        assertThat(port.list(owner, id, 10)).isNotNull().isEmpty()
        assertThat(port.detail(owner, id, UUID.randomUUID())).isNull()
    }

    @Test
    fun listOrdersByNewestThenUnsignedIdAndHonorsTheLimit() {
        seedJournal(owner, id, 0)
        val same = Instant.parse("2026-08-12T05:30:00.000001Z")
        val oldest = record("ffffffff-ffff-4fff-bfff-ffffffffffff", same.minusNanos(1_000))
        val low = record("10000000-0000-4000-8000-000000000000", same)
        // 최상위 비트가 1인 ID는 부호 있는 비교에서는 앞 ID보다 작아진다.
        val high = record("f0000000-0000-4000-8000-000000000000", same)
        val newest = record("00000000-0000-4000-8000-000000000001", same.plusNanos(1_000))
        listOf(low, newest, oldest, high).forEachIndexed { index, item -> seedRetrospective(item, "seed-$index") }

        assertThat(port.list(owner, id, 10)).containsExactly(newest, high, low, oldest)
        assertThat(port.list(owner, id, 2)).containsExactly(newest, high)
    }

    @Test
    fun concurrentAppendsWithTheSameKeyStoreExactlyOneRecord() {
        seedJournal(owner, id, 0)

        val results = concurrently(8) { append("k", full) }

        val appended = results.filterIsInstance<JournalRetrospectiveAppendResult.Appended>().single()
        assertThat(results.filterIsInstance<JournalRetrospectiveAppendResult.Replayed>())
            .hasSize(7)
            .allMatch { it.retrospective == appended.retrospective }
        assertThat(port.list(owner, id, 10)).containsExactly(appended.retrospective)
    }

    @Test
    fun concurrentAppendsWithTheSameKeyButDifferentContentKeepOnlyTheWinner() {
        seedJournal(owner, id, 0)

        val results = concurrently(8) { index -> append("k", full.copy(body = "내용 $index")) }

        val appended = results.filterIsInstance<JournalRetrospectiveAppendResult.Appended>().single()
        assertThat(results.count { it == JournalRetrospectiveAppendResult.KeyReused }).isEqualTo(7)
        assertThat(port.list(owner, id, 10)).containsExactly(appended.retrospective)
    }

    @Test
    fun listReturnsEveryRequestedRecordEvenWhenAllAreAtTheMaximumLength() {
        seedJournal(owner, id, 0)
        val longest = RetrospectiveContent(0, "가".repeat(4_000), "나".repeat(2_000), "다".repeat(2_000), "라".repeat(2_000))
        val base = Instant.parse("2026-08-12T05:30:00Z")
        val records = (0 until 52L).map { JournalRetrospective(UUID.randomUUID(), id, base.plusSeconds(it), longest) }
        records.forEachIndexed { index, item -> seedRetrospective(item, "seed-$index") }

        assertThat(port.list(owner, id, 51)).isEqualTo(records.reversed().take(51))
    }

    @Test
    fun concurrentAppendsWithDifferentKeysAreAllStored() {
        seedJournal(owner, id, 0)

        val results = concurrently(8) { index -> append("k-$index", full) }

        assertThat(port.list(owner, id, 10)).containsExactlyInAnyOrderElementsOf(results.map(::appended))
    }

    private fun append(
        key: String,
        content: RetrospectiveContent,
        user: IdentityUserId = owner,
        journalId: UUID = id,
        retrospectiveId: UUID = UUID.randomUUID(),
    ) = port.append(JournalRetrospectiveAppendRequest(user, journalId, retrospectiveId, key, content))

    private fun appended(result: JournalRetrospectiveAppendResult): JournalRetrospective {
        assertThat(result).isInstanceOf(JournalRetrospectiveAppendResult.Appended::class.java)
        return (result as JournalRetrospectiveAppendResult.Appended).retrospective
    }

    private fun record(retrospectiveId: String, createdAt: Instant) =
        JournalRetrospective(UUID.fromString(retrospectiveId), id, createdAt, full)

    private fun <T> concurrently(count: Int, block: (Int) -> T): List<T> {
        val start = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(count)
        try {
            val futures = (0 until count).map { index ->
                workers.submit(Callable {
                    start.await()
                    block(index)
                })
            }
            start.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }
    }
}
