package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalEditChange
import labs.ranikun.finance.journal.application.JournalEditContent
import labs.ranikun.finance.journal.application.JournalEditUnitRequest
import labs.ranikun.finance.journal.application.JournalEditUnitResult
import labs.ranikun.finance.journal.application.JournalLifecycleTarget
import labs.ranikun.finance.journal.application.JournalMutationUnitPort
import labs.ranikun.finance.journal.application.JournalTransitionUnitRequest
import labs.ranikun.finance.journal.application.JournalTransitionUnitResult
import labs.ranikun.finance.journal.domain.JournalType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import org.springframework.dao.TransientDataAccessResourceException
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.ConditionCheck
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * DynamoDB Local(Testcontainers)에서 [JournalMutationUnitPortContractTests]를 돌린다. Docker가 없으면 시험이 실패한다.
 * 모든 시험이 끝날 때 본문과 활성·삭제 목록 항목이 맞는지 함께 확인한다. 공통 시험의 실패·경합 경우도 같은 확인을 받는다.
 */
class DynamoDbJournalMutationUnitPortContractTests : JournalMutationUnitPortContractTests() {

    private lateinit var store: DynamoDbJournalMutationTestStore

    private val owner = IdentityUserId("tck-user-a")
    private val stranger = IdentityUserId("tck-user-b")
    private val id = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e1")
    private val content = JournalEditContent.Study("title", "content", listOf("q"))

    override val port: JournalMutationUnitPort get() = store.mutations

    override fun prepareStore() {
        store = DynamoDbJournalMutationTestStore()
    }

    @AfterEach
    fun listItemsMatchBodies() {
        store.assertListItemsMatchBodies(owner)
        store.assertListItemsMatchBodies(stranger)
    }

    override fun seed(owner: IdentityUserId, journalId: UUID, content: JournalEditContent, revision: Long) =
        store.seedActive(owner, journalId, content, revision)

    override fun stored(journalId: UUID): StoredJournal = store.stored(owner, journalId)

    /** 트랜잭션 끝에 항상 실패하는 조건을 붙여, 앞선 쓰기가 모두 유효한 트랜잭션을 DynamoDB Local이 실제로 취소하게 한다. */
    override fun whileFinalWriteFails(block: () -> Unit) {
        val real = DynamoDbLocalFixture.clientForTest()
        Mockito.doAnswer { call ->
            val request = call.getArgument<TransactWriteItemsRequest>(0)
            real.transactWriteItems(request.toBuilder().transactItems(request.transactItems() + alwaysFailing(request)).build())
        }.`when`(store.client).transactWriteItems(any(TransactWriteItemsRequest::class.java))
        try {
            block()
        } finally {
            Mockito.reset(store.client)
        }
    }

    private fun alwaysFailing(request: TransactWriteItemsRequest): TransactWriteItem {
        val key = mapOf("pk" to "tck-missing", "sk" to "tck-missing").mapValues { AttributeValue.builder().s(it.value).build() }
        val check = ConditionCheck.builder()
            .tableName(request.transactItems().first().update().tableName())
            .key(key)
            .conditionExpression("attribute_exists(pk)")
            .build()
        return TransactWriteItem.builder().conditionCheck(check).build()
    }

    @Test
    fun legacyDeletedBodyWithoutListSwapIsConfirmedAndCanBeRestored() {
        store.seedActive(owner, id, content, 0)
        store.markBodyDeletedOnly(owner, id)

        assertThat(transition(owner, 0, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.AlreadyInState(1))
        assertThat(transition(owner, 1, JournalLifecycleTarget.ACTIVE)).isEqualTo(JournalTransitionUnitResult.Applied(2))

        assertThat(stored(id)).isEqualTo(StoredJournal(2, false, content))
    }

    @Test
    fun sameIdInAnotherPartitionIsUntouched() {
        store.seedActive(owner, id, content, 0)
        store.seedActive(stranger, id, content, 0)
        val before = store.body(stranger, id)

        transition(owner, 0, JournalLifecycleTarget.DELETED)

        assertThat(store.body(stranger, id)).isEqualTo(before)
        assertThat(store.deletedList.findDeleted(stranger, 10)).isEmpty()
        assertThat(store.deletedList.findDeleted(owner, 10).map { it.journalId }).containsExactly(id)
    }

    @Test
    fun mutationsKeepCreationFieldsUnchanged() {
        store.seedActive(owner, id, content, 0)
        val before = store.body(owner, id)

        edit(0)
        transition(owner, 1, JournalLifecycleTarget.DELETED)
        transition(owner, 2, JournalLifecycleTarget.ACTIVE)

        val changed = setOf("title", "revision", "updatedAt")
        assertThat(store.body(owner, id) - changed).isEqualTo(before - changed)
    }

    @Test
    fun interleavedMutationsFromManyCallersAdvanceTheRevisionOncePerAppliedChange() {
        store.seedActive(owner, id, content, 0)
        val executor = Executors.newFixedThreadPool(CALLERS)
        val applied = try {
            executor.invokeAll(List(CALLERS) { caller -> Callable { (0 until ROUNDS).count { mutateOnce(caller + it) } } })
                .sumOf { it.get(60, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }

        assertThat(applied).isPositive()
        assertThat(stored(id).revision).isEqualTo(applied.toLong())
    }

    @Test
    fun editLosesToADeleteCommittedJustBeforeItsWrite() {
        store.seedActive(owner, id, content, 0)
        store.beforeNextWrite { assertApplied(1, transition(owner, 0, JournalLifecycleTarget.DELETED)) }

        assertThat(edit(0)).isEqualTo(JournalEditUnitResult.NotFound)

        assertThat(stored(id)).isEqualTo(StoredJournal(1, true, content))
    }

    @Test
    fun deleteLosesToAnEditCommittedJustBeforeItsWrite() {
        store.seedActive(owner, id, content, 0)
        store.beforeNextWrite { assertThat(edit(0)).isEqualTo(JournalEditUnitResult.Applied(1)) }

        assertThat(transition(owner, 0, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.RevisionConflict)

        assertThat(stored(id)).isEqualTo(StoredJournal(1, false, content.copy(title = "edited-0")))
    }

    @Test
    fun staleDeleteCannotUndoADeleteAndRestoreCommittedJustBeforeItsWrite() {
        store.seedActive(owner, id, content, 0)
        store.beforeNextWrite {
            assertApplied(1, transition(owner, 0, JournalLifecycleTarget.DELETED))
            assertApplied(2, transition(owner, 1, JournalLifecycleTarget.ACTIVE))
        }

        assertThat(transition(owner, 0, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.RevisionConflict)

        assertThat(stored(id)).isEqualTo(StoredJournal(2, false, content))
    }

    @Test
    fun staleRestoreCannotReviveAJournalDeletedAgainJustBeforeItsWrite() {
        store.seedActive(owner, id, content, 0)
        assertApplied(1, transition(owner, 0, JournalLifecycleTarget.DELETED))
        store.beforeNextWrite {
            assertApplied(2, transition(owner, 1, JournalLifecycleTarget.ACTIVE))
            assertApplied(3, transition(owner, 2, JournalLifecycleTarget.DELETED))
        }

        assertThat(transition(owner, 1, JournalLifecycleTarget.ACTIVE)).isEqualTo(JournalTransitionUnitResult.RevisionConflict)

        assertThat(stored(id)).isEqualTo(StoredJournal(3, true, content))
    }

    private fun assertApplied(revision: Long, result: JournalTransitionUnitResult) {
        assertThat(result).isEqualTo(JournalTransitionUnitResult.Applied(revision))
    }

    /** 방금 읽은 리비전으로 수정·삭제·복구 중 하나를 시도한다. 적용됐으면 true. */
    private fun mutateOnce(turn: Int): Boolean {
        val current = stored(id)
        return try {
            when {
                current.deleted -> transition(owner, current.revision, JournalLifecycleTarget.ACTIVE) is JournalTransitionUnitResult.Applied
                turn % 2 == 0 -> transition(owner, current.revision, JournalLifecycleTarget.DELETED) is JournalTransitionUnitResult.Applied
                else -> edit(current.revision) is JournalEditUnitResult.Applied
            }
        } catch (_: TransientDataAccessResourceException) {
            // 계속 밀린 요청은 아무것도 쓰지 않고 끝난다. 적용으로 세지 않아도 리비전과 맞아야 한다.
            false
        }
    }

    private fun transition(who: IdentityUserId, expected: Long, target: JournalLifecycleTarget) =
        port.transition(JournalTransitionUnitRequest(who, id, expected, target))

    private fun edit(expected: Long) = port.edit(
        JournalEditUnitRequest(
            owner,
            id,
            object : JournalEditChange {
                override fun expectedRevision(): Long = expected
                override fun contentFor(type: JournalType): JournalEditContent = content.copy(title = "edited-$expected")
            },
        ),
    )

    private companion object {
        const val CALLERS = 6
        const val ROUNDS = 15
    }
}
