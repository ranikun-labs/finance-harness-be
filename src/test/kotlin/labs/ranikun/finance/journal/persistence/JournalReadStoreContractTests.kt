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
 * 구현체(현재 JDBC 어댑터, 향후 DynamoDB 구현)는 이 추상 클래스를 상속해 같은 규칙을 통과해야 한다.
 * 조회 경로에는 금액·수량·통화 필드가 없다(저장 안 함). 이후 가격·수량이 추가되면 10진 정밀도 계약을 여기에 더한다.
 */
abstract class JournalReadStoreContractTests {

    protected abstract val store: JournalReadStore

    /** 구현체 저장소에 투자 일지를 직접 심는다(포트 밖 경로). */
    protected abstract fun seedInvestment(owner: String, id: UUID, occurredAt: Instant, assetName: String = "삼성전자")

    protected abstract fun seedStudy(owner: String, id: UUID, occurredAt: Instant, title: String, questions: List<String>)

    protected abstract fun softDelete(id: UUID)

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
}
