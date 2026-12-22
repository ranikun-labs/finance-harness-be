package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalDeletedListPort
import labs.ranikun.finance.journal.application.JournalDeletedRecord
import labs.ranikun.finance.journal.application.JournalEditContent
import labs.ranikun.finance.journal.application.JournalLifecycleTarget
import labs.ranikun.finance.journal.application.JournalTransitionUnitRequest
import labs.ranikun.finance.journal.application.JournalTransitionUnitResult
import labs.ranikun.finance.journal.domain.JournalAction
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import software.amazon.awssdk.services.dynamodb.model.QueryRequest
import java.time.Instant
import java.util.UUID

/**
 * DynamoDB Local(Testcontainers)에서 [JournalDeletedListPortContractTests]를 돌린다. Docker가 없으면 시험이 실패한다.
 * 삭제 목록 항목은 실제 삭제 경로로만 만든다. 삭제 시각은 시계를 고정해 맞춘다.
 */
class DynamoDbJournalDeletedListPortContractTests : JournalDeletedListPortContractTests() {

    private lateinit var store: DynamoDbJournalMutationTestStore

    override val port: JournalDeletedListPort get() = store.deletedList

    override fun prepareStore() {
        store = DynamoDbJournalMutationTestStore()
    }

    override fun seedDeleted(owner: IdentityUserId, record: JournalDeletedRecord) {
        val content = if (record.type == "investment") {
            JournalEditContent.Investment("Asset", JournalAction.BUY, "reasoning", null)
        } else {
            study
        }
        store.seedActive(owner, record.journalId, content, record.revision - 1)
        store.clock.fixed = record.deletedAt
        delete(owner, record.journalId, record.revision - 1)
        store.clock.fixed = null
    }

    override fun seedActive(owner: IdentityUserId, journalId: UUID) = store.seedActive(owner, journalId, study, 0)

    override fun restore(owner: IdentityUserId, record: JournalDeletedRecord) =
        transition(owner, record.journalId, record.revision, JournalLifecycleTarget.ACTIVE)

    override fun delete(owner: IdentityUserId, journalId: UUID, expectedRevision: Long) =
        transition(owner, journalId, expectedRevision, JournalLifecycleTarget.DELETED)

    private fun transition(owner: IdentityUserId, journalId: UUID, expected: Long, target: JournalLifecycleTarget) {
        val result = store.mutations.transition(JournalTransitionUnitRequest(owner, journalId, expected, target))
        assertThat(result).isEqualTo(JournalTransitionUnitResult.Applied(expected + 1))
    }

    @Test
    fun continuesAfterAnEarlyPageCutWithoutGapOrDuplicate() {
        val owner = IdentityUserId("tck-user-a")
        val records = (1L..5L).map { JournalDeletedRecord(UUID(0x0190e8f08a007000, it), "study", 1, base.plusSeconds(it)) }
        records.forEach { seedDeleted(owner, it) }
        // 응답이 요청 수보다 일찍 잘리는 경우(1MB 한도)를 흉내 내려고 실제 Query의 한도를 2로 낮춘다.
        val real = DynamoDbLocalFixture.clientForTest()
        Mockito.doAnswer { call -> real.query(call.getArgument<QueryRequest>(0).toBuilder().limit(2).build()) }
            .`when`(store.client).query(any(QueryRequest::class.java))

        assertThat(port.findDeleted(owner, 101)).isEqualTo(records.reversed())
    }

    private val study = JournalEditContent.Study("title", "content", emptyList())
    private val base = Instant.parse("2026-08-12T05:30:00.123456Z")
}
