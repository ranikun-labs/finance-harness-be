package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalCursor
import labs.ranikun.finance.journal.application.JournalReadStore
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * [JournalReadStore] 포트 계약 테스트.
 * 구현체(JDBC 어댑터, DynamoDB 구현)는 이 추상 클래스를 상속해 같은 규칙을 통과해야 한다.
 * 조회 경로에는 금액·수량·통화 필드가 없다(저장 안 함). 이후 가격·수량이 추가되면 10진 정밀도 계약을 여기에 더한다.
 */
abstract class JournalReadStoreContractTests {

    protected abstract val store: JournalReadStore

    /** 구현체 저장소에 투자 일지를 심는다(포트 밖 경로). DynamoDB 구현은 생성 포트로 실제 저장한다. */
    protected abstract fun seedInvestment(owner: String, id: UUID, occurredAt: Instant, assetName: String = "삼성전자")

    protected abstract fun seedStudy(owner: String, id: UUID, occurredAt: Instant, title: String, questions: List<String>)

    protected abstract fun softDelete(id: UUID)

    /** 삭제한 Journal을 실제 복구 경로로 되돌린다. */
    protected abstract fun restore(id: UUID)

    private val a = IdentityUserId("contract-user-a")
    private val b = IdentityUserId("contract-user-b")
    private val t0 = Instant.parse("2026-08-12T05:30:00Z")

    private fun id(n: Int) = UUID.fromString("0190e8f0-8a00-7000-8000-%012d".format(n))

    @Test
    fun detailReturnsInvestmentFieldsForOwner() {
        seedInvestment("contract-user-a", id(1), t0, "카카오")

        val record = store.findDetail(a, id(1))!!

        assertThat(record.journalId).isEqualTo(id(1))
        assertThat(record.type).isEqualTo("investment")
        assertThat(record.assetName).isEqualTo("카카오")
        assertThat(record.title).isNull()
    }

    @Test
    fun detailReturnsStudyWithQuestionsInPositionOrder() {
        seedStudy("contract-user-a", id(2), t0, "금리", listOf("첫째", "둘째", "셋째"))

        val record = store.findDetail(a, id(2))!!

        assertThat(record.type).isEqualTo("study")
        assertThat(record.title).isEqualTo("금리")
        assertThat(record.openQuestions).containsExactly("첫째", "둘째", "셋째")
        assertThat(store.findStudyOpenQuestions(a, id(2))).containsExactly("첫째", "둘째", "셋째")
    }

    @Test
    fun otherOwnerCannotReadDetailOrQuestions() {
        seedStudy("contract-user-a", id(3), t0, "비공개", listOf("질문"))

        assertThat(store.findDetail(b, id(3))).isNull()
        assertThat(store.findStudyOpenQuestions(b, id(3))).isEmpty()
    }

    @Test
    fun softDeletedJournalIsHiddenFromDetailQuestionsAndList() {
        seedStudy("contract-user-a", id(4), t0, "삭제됨", listOf("질문"))
        softDelete(id(4))

        assertThat(store.findDetail(a, id(4))).isNull()
        assertThat(store.findStudyOpenQuestions(a, id(4))).isEmpty()
        assertThat(store.findList(a, null, 10).map { it.journalId }).doesNotContain(id(4))
    }

    @Test
    fun listIsOwnerScopedAndOrderedByOccurredAtThenIdDescending() {
        seedInvestment("contract-user-a", id(10), t0)
        seedInvestment("contract-user-a", id(12), t0.plusSeconds(60))
        seedInvestment("contract-user-a", id(11), t0.plusSeconds(60))
        seedInvestment("contract-user-b", id(13), t0.plusSeconds(120))

        val ids = store.findList(a, null, 10).map { it.journalId }

        assertThat(ids).containsExactly(id(12), id(11), id(10))
    }

    @Test
    fun listHonorsLimitPlusOne() {
        (20..24).forEach { seedInvestment("contract-user-a", id(it), t0.plusSeconds(it.toLong())) }

        assertThat(store.findList(a, null, 3)).hasSize(3)
    }

    @Test
    fun cursorPagesHaveNoGapOrDuplicateWithSameTimestamp() {
        (30..34).forEach { seedInvestment("contract-user-a", id(it), t0) }

        val page1 = store.findList(a, null, 3)
        val last = page1.last()
        val page2 = store.findList(a, JournalCursor(1, last.occurredAtUtc, last.journalId), 3)

        assertThat((page1 + page2).map { it.journalId }).containsExactly(id(34), id(33), id(32), id(31), id(30))
    }

    @Test
    fun typeFilterReturnsOnlyThatTypeAndKeepsCursorPaging() {
        seedInvestment("contract-user-a", id(40), t0.plusSeconds(1))
        seedStudy("contract-user-a", id(41), t0.plusSeconds(2), "공부", emptyList())
        seedStudy("contract-user-a", id(42), t0.plusSeconds(3), "공부2", emptyList())

        val page1 = store.findList(a, null, 1, "study")
        val last = page1.single()
        val page2 = store.findList(a, JournalCursor(2, last.occurredAtUtc, last.journalId, "study"), 5, "study")

        assertThat(page1.map { it.journalId }).containsExactly(id(42))
        assertThat(page2.map { it.journalId }).containsExactly(id(41))
    }

    @Test
    fun foreignOwnersCursorNeverExposesOtherOwnersJournals() {
        seedInvestment("contract-user-a", id(50), t0.plusSeconds(10))
        seedInvestment("contract-user-b", id(51), t0.plusSeconds(20))
        seedInvestment("contract-user-b", id(52), t0.plusSeconds(5))
        val aCursorItem = store.findList(a, null, 1).single()
        val foreignCursor = JournalCursor(1, aCursorItem.occurredAtUtc, aCursorItem.journalId)

        val rows = store.findList(b, foreignCursor, 10).map { it.journalId }

        assertThat(rows).containsExactly(id(52))
    }

    @Test
    fun walkingAllPagesHasNoGapOrDuplicateIncludingHighBitIdsAndMicrosecondTimes() {
        val sameInstant = t0.plusNanos(123_456_000)
        val highBit = UUID.fromString("f0000000-0000-7000-8000-000000000001")
        seedInvestment("contract-user-a", id(60), sameInstant)
        seedInvestment("contract-user-a", highBit, sameInstant)
        seedInvestment("contract-user-a", id(61), sameInstant)
        seedInvestment("contract-user-a", id(62), t0.plusNanos(123_457_000))
        seedInvestment("contract-user-a", id(63), sameInstant.minusNanos(1_000))

        val walked = mutableListOf<UUID>()
        var cursor: JournalCursor? = null
        var pages = 0
        while (true) {
            // 반복 상한: 중복 커서로 무한히 도는 구현을 실패로 잡는다(5건을 2건씩 읽으면 4페이지 안에 끝난다).
            check(++pages <= MAX_WALK_PAGES) { "pagination did not terminate" }
            val page = store.findList(a, cursor, 2)
            if (page.isEmpty()) break
            walked += page.map { it.journalId }
            val last = page.last()
            cursor = JournalCursor(1, last.occurredAtUtc, last.journalId)
        }

        // 시각 내림차순, 같은 시각은 id 내림차순(PostgreSQL uuid 바이트 순서와 같다. 최상위 비트가 1인 id 포함).
        assertThat(walked).containsExactly(id(62), highBit, id(61), id(60), id(63))
    }

    @Test
    fun deletedItemsDoNotShortenPagesOrHideLiveOnes() {
        (70..74).forEach { seedInvestment("contract-user-a", id(it), t0.plusSeconds(it.toLong())) }
        (70..74).forEach { softDelete(id(it)) }
        seedInvestment("contract-user-a", id(75), t0.plusSeconds(1))
        seedInvestment("contract-user-a", id(76), t0)

        val rows = store.findList(a, null, 2).map { it.journalId }

        assertThat(rows).containsExactly(id(75), id(76))
    }

    @Test
    fun restoredJournalsReturnToTheirOriginalPlaceAcrossPages() {
        (90..95).forEach { seedInvestment("contract-user-a", id(it), t0.plusSeconds((it / 2).toLong())) }
        listOf(91, 92, 94).forEach { softDelete(id(it)) }
        listOf(92, 91).forEach { restore(id(it)) }

        val walked = mutableListOf<UUID>()
        var cursor: JournalCursor? = null
        while (true) {
            val page = store.findList(a, cursor, 2)
            if (page.isEmpty()) break
            walked += page.map { it.journalId }
            cursor = JournalCursor(1, page.last().occurredAtUtc, page.last().journalId)
            check(walked.size <= MAX_WALK_PAGES) { "list walk did not finish" }
        }

        assertThat(walked).containsExactly(id(95), id(93), id(92), id(91), id(90))
        assertThat(store.findDetail(a, id(91))).isNotNull
        assertThat(store.findDetail(a, id(94))).isNull()
    }

    @Test
    fun listOrdersAcrossNegativeAndFutureYears() {
        // PostgreSQL이 저장하는 범위 안의 극단 연도(기원전, 0년, 9999년 말, 10000년 이후)도 시간 순서를 지킨다.
        val bcYear = java.time.LocalDateTime.of(-1, 12, 31, 23, 59, 59, 999_999_000).toInstant(java.time.ZoneOffset.UTC)
        val yearZero = java.time.LocalDateTime.of(0, 1, 1, 0, 0).toInstant(java.time.ZoneOffset.UTC)
        val year9999 = java.time.LocalDateTime.of(9999, 12, 31, 23, 59, 59, 999_999_000).toInstant(java.time.ZoneOffset.UTC)
        val year10000 = java.time.LocalDateTime.of(10000, 1, 1, 0, 0).toInstant(java.time.ZoneOffset.UTC)
        val year10000June = java.time.LocalDateTime.of(10000, 6, 1, 0, 0).toInstant(java.time.ZoneOffset.UTC)
        seedInvestment("contract-user-a", id(80), bcYear)
        seedInvestment("contract-user-a", id(81), yearZero)
        seedInvestment("contract-user-a", id(82), year9999)
        seedInvestment("contract-user-a", id(83), year10000)
        seedInvestment("contract-user-a", id(84), year10000June)

        val rows = store.findList(a, null, 10)

        assertThat(rows.map { it.journalId }).containsExactly(id(84), id(83), id(82), id(81), id(80))
        assertThat(rows.first().occurredAtUtc).isEqualTo(year10000June)
        assertThat(rows.last().occurredAtUtc).isEqualTo(bcYear)
    }

    companion object {
        /** 공통 시험의 반복 상한. 정상 구현은 훨씬 적게 쓴다. */
        private const val MAX_WALK_PAGES = 20
    }
}
