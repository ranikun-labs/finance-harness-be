package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.InvalidJournalEditException
import labs.ranikun.finance.journal.application.JOURNAL_MAX_REVISION
import labs.ranikun.finance.journal.application.JournalEditChange
import labs.ranikun.finance.journal.application.JournalEditContent
import labs.ranikun.finance.journal.application.JournalEditUnitRequest
import labs.ranikun.finance.journal.application.JournalEditUnitResult
import labs.ranikun.finance.journal.application.JournalLifecycleTarget
import labs.ranikun.finance.journal.application.JournalMutationUnitPort
import labs.ranikun.finance.journal.application.JournalTransitionUnitRequest
import labs.ranikun.finance.journal.application.JournalTransitionUnitResult
import labs.ranikun.finance.journal.domain.JournalAction
import labs.ranikun.finance.journal.domain.JournalEmotion
import labs.ranikun.finance.journal.domain.JournalType
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 저장소에서 다시 읽은 저널 상태. 삭제된 저널도 읽는다. */
data class StoredJournal(val revision: Long, val deleted: Boolean, val content: JournalEditContent)

/**
 * [JournalMutationUnitPort] 공통 계약 시험(TCK). 저장소가 달라도 같은 규칙을 통과해야 한다.
 * 구현별 차이(초기화, 준비 데이터, 원시 조회, 실패 주입)만 하위 클래스가 채운다.
 */
abstract class JournalMutationUnitPortContractTests {

    protected abstract val port: JournalMutationUnitPort

    /** 구현별 저장소를 비운다. 매 시험 전에 호출된다. */
    protected abstract fun prepareStore()

    /** 활성 저널을 주어진 리비전으로 직접 넣는다. */
    protected abstract fun seed(owner: IdentityUserId, journalId: UUID, content: JournalEditContent, revision: Long)

    /** 저장소의 현재 상태를 직접 읽는다. */
    protected abstract fun stored(journalId: UUID): StoredJournal

    /**
     * [block]을 실행하는 동안 리비전 0 → 1 변경의 마지막 쓰기가 실패하게 만든다.
     * 여러 번 나누어 쓰는 구현이라면 앞선 쓰기가 끝난 뒤 실패해야 원자성을 확인할 수 있다.
     */
    protected abstract fun whileFinalWriteFails(block: () -> Unit)

    private val owner = IdentityUserId("tck-user-a")
    private val stranger = IdentityUserId("tck-user-b")
    private val id = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000d1")
    private val original = JournalEditContent.Study("original", "original content", listOf("second", "first"))
    private val edited = JournalEditContent.Study("edited", "edited content", listOf("new-1", "new-2", "new-3"))

    @BeforeEach
    fun setUpStore() {
        prepareStore()
    }

    @Test
    fun editReplacesStudyContentAndAdvancesRevisionTogether() {
        seed(owner, id, original, 0)

        assertThat(edit(0, edited)).isEqualTo(JournalEditUnitResult.Applied(1))

        assertThat(stored(id)).isEqualTo(StoredJournal(1, false, edited))
    }

    @Test
    fun editReplacesInvestmentContentIncludingClearedEmotion() {
        seed(owner, id, JournalEditContent.Investment("Asset", JournalAction.WATCHING, "old", JournalEmotion.WAITING), 4)
        val corrected = JournalEditContent.Investment("Corrected", JournalAction.INTEREST, "new", null)

        assertThat(edit(4, corrected)).isEqualTo(JournalEditUnitResult.Applied(5))

        assertThat(stored(id)).isEqualTo(StoredJournal(5, false, corrected))
    }

    @Test
    fun editOfMissingOrForeignJournalIsNotFoundBeforeTheChangeIsEvaluated() {
        seed(owner, id, original, 0)

        assertThat(port.edit(JournalEditUnitRequest(stranger, id, UnreachableChange))).isEqualTo(JournalEditUnitResult.NotFound)
        assertThat(port.edit(JournalEditUnitRequest(owner, UUID.randomUUID(), UnreachableChange)))
            .isEqualTo(JournalEditUnitResult.NotFound)

        assertThat(stored(id)).isEqualTo(StoredJournal(0, false, original))
    }

    @Test
    fun editOfDeletedJournalIsNotFoundEvenWithTheCurrentRevision() {
        seed(owner, id, original, 0)
        transition(0, JournalLifecycleTarget.DELETED)

        assertThat(edit(1, edited)).isEqualTo(JournalEditUnitResult.NotFound)
        assertThat(edit(0, edited)).isEqualTo(JournalEditUnitResult.NotFound)
        assertThat(port.edit(JournalEditUnitRequest(owner, id, UnreachableChange))).isEqualTo(JournalEditUnitResult.NotFound)

        assertThat(stored(id)).isEqualTo(StoredJournal(1, true, original))
    }

    @Test
    fun editWithDifferentRevisionConflictsBeforeContentIsEvaluated() {
        seed(owner, id, original, 3)

        for (revision in listOf(2L, 4L)) {
            val result = port.edit(JournalEditUnitRequest(owner, id, change(revision) { error("content must not be evaluated") }))
            assertThat(result).isEqualTo(JournalEditUnitResult.RevisionConflict)
        }

        assertThat(stored(id)).isEqualTo(StoredJournal(3, false, original))
    }

    @Test
    fun exhaustedRevisionConflictsForEveryMutation() {
        seed(owner, id, original, JOURNAL_MAX_REVISION)

        assertThat(edit(JOURNAL_MAX_REVISION, edited)).isEqualTo(JournalEditUnitResult.RevisionConflict)
        assertThat(transition(JOURNAL_MAX_REVISION, JournalLifecycleTarget.DELETED))
            .isEqualTo(JournalTransitionUnitResult.RevisionConflict)

        assertThat(stored(id)).isEqualTo(StoredJournal(JOURNAL_MAX_REVISION, false, original))
    }

    @Test
    fun rejectedChangePropagatesUnchangedAndWritesNothing() {
        seed(owner, id, original, 0)
        val rejectedRevision = InvalidJournalEditException("expectedRevision")
        val rejectedContent = InvalidJournalEditException("title")

        assertThatThrownBy { port.edit(JournalEditUnitRequest(owner, id, change({ throw rejectedRevision }) { edited })) }
            .isSameAs(rejectedRevision)
        assertThatThrownBy { port.edit(JournalEditUnitRequest(owner, id, change(0) { throw rejectedContent })) }
            .isSameAs(rejectedContent)

        assertThat(stored(id)).isEqualTo(StoredJournal(0, false, original))
    }

    @Test
    fun contentReceivesTheStoredTypeAndAMismatchWritesNothing() {
        seed(owner, id, original, 0)
        val seen = mutableSetOf<JournalType>()
        val mismatched = JournalEditContent.Investment("Asset", JournalAction.BUY, "reasoning", null)

        assertThatThrownBy {
            port.edit(JournalEditUnitRequest(owner, id, change(0) { type -> seen.add(type); mismatched }))
        }.isInstanceOf(IllegalStateException::class.java)

        assertThat(seen).containsExactly(JournalType.STUDY)
        assertThat(stored(id)).isEqualTo(StoredJournal(0, false, original))
    }

    @Test
    fun repeatedDeleteAndRestoreConfirmStateWithoutWritingAgain() {
        seed(owner, id, original, 0)

        assertThat(transition(0, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.Applied(1))
        repeat(2) {
            assertThat(transition(0, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.AlreadyInState(1))
        }
        assertThat(stored(id)).isEqualTo(StoredJournal(1, true, original))

        assertThat(transition(1, JournalLifecycleTarget.ACTIVE)).isEqualTo(JournalTransitionUnitResult.Applied(2))
        repeat(2) {
            assertThat(transition(1, JournalLifecycleTarget.ACTIVE)).isEqualTo(JournalTransitionUnitResult.AlreadyInState(2))
        }
        // 복구 뒤 늦게 도착한 첫 삭제 재시도가 저널을 다시 지우면 안 된다.
        assertThat(transition(0, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.RevisionConflict)
        assertThat(stored(id)).isEqualTo(StoredJournal(2, false, original))
    }

    @Test
    fun transitionConflictsWhenRevisionOrStateDoesNotMatch() {
        seed(owner, id, original, 5)

        assertThat(transition(4, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.RevisionConflict)
        assertThat(transition(6, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.RevisionConflict)
        // 이미 활성인데 현재 리비전을 그대로 보낸 복구는 재시도로 볼 근거가 없다.
        assertThat(transition(5, JournalLifecycleTarget.ACTIVE)).isEqualTo(JournalTransitionUnitResult.RevisionConflict)
        assertThat(stored(id)).isEqualTo(StoredJournal(5, false, original))

        transition(5, JournalLifecycleTarget.DELETED)
        assertThat(transition(6, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.RevisionConflict)
        assertThat(transition(5, JournalLifecycleTarget.ACTIVE)).isEqualTo(JournalTransitionUnitResult.RevisionConflict)
        assertThat(stored(id)).isEqualTo(StoredJournal(6, true, original))
    }

    @Test
    fun confirmationDependsOnlyOnObservedStateNotOnWhoAdvancedTheRevision() {
        // 상태 확인은 실행 영수증이 아니다: 수정으로 1이 된 활성 저널에 기대 0으로 복구를 보내도 활성으로 확인된다.
        seed(owner, id, original, 0)
        edit(0, edited)

        assertThat(transition(0, JournalLifecycleTarget.ACTIVE)).isEqualTo(JournalTransitionUnitResult.AlreadyInState(1))
        assertThat(stored(id)).isEqualTo(StoredJournal(1, false, edited))
    }

    @Test
    fun transitionOfMissingOrForeignJournalIsNotFound() {
        seed(owner, id, original, 0)

        assertThat(transition(0, JournalLifecycleTarget.DELETED, stranger)).isEqualTo(JournalTransitionUnitResult.NotFound)
        assertThat(port.transition(JournalTransitionUnitRequest(owner, UUID.randomUUID(), 0, JournalLifecycleTarget.DELETED)))
            .isEqualTo(JournalTransitionUnitResult.NotFound)
        assertThat(stored(id)).isEqualTo(StoredJournal(0, false, original))

        transition(0, JournalLifecycleTarget.DELETED)
        assertThat(transition(1, JournalLifecycleTarget.ACTIVE, stranger)).isEqualTo(JournalTransitionUnitResult.NotFound)
        assertThat(stored(id)).isEqualTo(StoredJournal(1, true, original))
    }

    @Test
    fun failedEditLeavesNothingAndCanBeRetried() {
        seed(owner, id, original, 0)

        whileFinalWriteFails {
            assertThatThrownBy { edit(0, edited) }.isInstanceOf(RuntimeException::class.java)
        }

        assertThat(stored(id)).isEqualTo(StoredJournal(0, false, original))
        assertThat(edit(0, edited)).isEqualTo(JournalEditUnitResult.Applied(1))
    }

    @Test
    fun failedTransitionLeavesNothingAndCanBeRetried() {
        seed(owner, id, original, 0)

        whileFinalWriteFails {
            assertThatThrownBy { transition(0, JournalLifecycleTarget.DELETED) }.isInstanceOf(RuntimeException::class.java)
        }

        assertThat(stored(id)).isEqualTo(StoredJournal(0, false, original))
        assertThat(transition(0, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.Applied(1))
    }

    @Test
    fun concurrentEditsWithTheSameRevisionApplyExactlyOne() {
        seed(owner, id, original, 0)
        val other = JournalEditContent.Study("other", "other content", emptyList())

        val (first, second) = race({ edit(0, edited) }, { edit(0, other) })

        assertThat(listOf(first, second))
            .containsExactlyInAnyOrder(JournalEditUnitResult.Applied(1), JournalEditUnitResult.RevisionConflict)
        val winner = if (first is JournalEditUnitResult.Applied) edited else other
        assertThat(stored(id)).isEqualTo(StoredJournal(1, false, winner))
    }

    @Test
    fun concurrentEditAndDeleteApplyExactlyOne() {
        seed(owner, id, original, 0)

        val (editResult, deleteResult) = race({ edit(0, edited) }, { transition(0, JournalLifecycleTarget.DELETED) })

        if (editResult == JournalEditUnitResult.Applied(1)) {
            assertThat(deleteResult).isEqualTo(JournalTransitionUnitResult.RevisionConflict)
            assertThat(stored(id)).isEqualTo(StoredJournal(1, false, edited))
        } else {
            assertThat(editResult).isEqualTo(JournalEditUnitResult.NotFound)
            assertThat(deleteResult).isEqualTo(JournalTransitionUnitResult.Applied(1))
            assertThat(stored(id)).isEqualTo(StoredJournal(1, true, original))
        }
    }

    @Test
    fun concurrentDeletesWithTheSameRevisionApplyOnceAndTheOtherConfirms() {
        seed(owner, id, original, 0)

        val (first, second) = race({ transition(0, JournalLifecycleTarget.DELETED) }, { transition(0, JournalLifecycleTarget.DELETED) })

        assertThat(listOf(first, second))
            .containsExactlyInAnyOrder(JournalTransitionUnitResult.Applied(1), JournalTransitionUnitResult.AlreadyInState(1))
        assertThat(stored(id)).isEqualTo(StoredJournal(1, true, original))
    }

    @Test
    fun restoreRacingWithARetriedDeleteAlwaysEndsActive() {
        seed(owner, id, original, 0)
        transition(0, JournalLifecycleTarget.DELETED)

        val (restore, retriedDelete) =
            race({ transition(1, JournalLifecycleTarget.ACTIVE) }, { transition(0, JournalLifecycleTarget.DELETED) })

        assertThat(restore).isEqualTo(JournalTransitionUnitResult.Applied(2))
        // 재시도가 복구보다 먼저 읽었으면 삭제 상태 확인, 나중이면 충돌이다. 어느 쪽도 다시 지우지 않는다.
        assertThat(retriedDelete).isIn(JournalTransitionUnitResult.AlreadyInState(1), JournalTransitionUnitResult.RevisionConflict)
        assertThat(stored(id)).isEqualTo(StoredJournal(2, false, original))
    }

    private fun edit(expected: Long, content: JournalEditContent) =
        port.edit(JournalEditUnitRequest(owner, id, change(expected) { content }))

    private fun transition(expected: Long, target: JournalLifecycleTarget, who: IdentityUserId = owner) =
        port.transition(JournalTransitionUnitRequest(who, id, expected, target))

    private fun change(expected: Long, content: (JournalType) -> JournalEditContent) = change({ expected }, content)

    private fun change(expected: () -> Long, content: (JournalType) -> JournalEditContent) = object : JournalEditChange {
        override fun expectedRevision(): Long = expected()
        override fun contentFor(type: JournalType): JournalEditContent = content(type)
    }

    private object UnreachableChange : JournalEditChange {
        override fun expectedRevision(): Long = error("expected revision must not be evaluated")
        override fun contentFor(type: JournalType): JournalEditContent = error("content must not be evaluated")
    }

    private fun race(first: () -> Any, second: () -> Any): Pair<Any, Any> {
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val futures = listOf(first, second).map { action ->
                executor.submit(Callable { start.await(); action() })
            }
            start.countDown()
            return futures[0].get(20, TimeUnit.SECONDS) to futures[1].get(20, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }
}
