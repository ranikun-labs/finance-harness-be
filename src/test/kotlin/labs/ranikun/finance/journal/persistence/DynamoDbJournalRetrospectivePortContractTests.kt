package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalEditChange
import labs.ranikun.finance.journal.application.JournalEditContent
import labs.ranikun.finance.journal.application.JournalEditUnitRequest
import labs.ranikun.finance.journal.application.JournalEditUnitResult
import labs.ranikun.finance.journal.application.JournalLifecycleTarget
import labs.ranikun.finance.journal.application.JournalRetrospective
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendRequest
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendResult
import labs.ranikun.finance.journal.application.JournalRetrospectivePort
import labs.ranikun.finance.journal.application.JournalTransitionUnitRequest
import labs.ranikun.finance.journal.application.JournalTransitionUnitResult
import labs.ranikun.finance.journal.application.RetrospectiveContent
import labs.ranikun.finance.journal.domain.JournalType
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import org.springframework.dao.DataAccessException
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import java.util.UUID

/**
 * DynamoDB Local(Testcontainers)에서 [JournalRetrospectivePortContractTests]를 돌린다. Docker가 없으면 시험이 실패한다.
 * 모든 시험이 끝날 때 회고 본문·목록·멱등 기록이 한 건씩 짝을 이루는지 함께 확인한다.
 * 저널 변경과의 경합은 읽기와 쓰기 사이에 경쟁 변경을 실제로 커밋시켜 확인한다.
 */
class DynamoDbJournalRetrospectivePortContractTests : JournalRetrospectivePortContractTests() {

    private lateinit var store: DynamoDbJournalMutationTestStore

    private val user = IdentityUserId("tck-user-a")
    private val journal = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e1")
    private val study = JournalEditContent.Study("title", "content", listOf("q"))
    private val content = RetrospectiveContent(0, "돌아본 내용", null, null, null)

    override val port: JournalRetrospectivePort get() = store.retrospectives

    override fun prepareStore() {
        store = DynamoDbJournalMutationTestStore()
    }

    override fun seedJournal(owner: IdentityUserId, journalId: UUID, revision: Long) =
        store.seedActive(owner, journalId, study, revision)

    override fun changeJournal(journalId: UUID, revision: Long, deleted: Boolean) =
        store.changeBody(user, journalId, revision, deleted)

    override fun journalRevision(journalId: UUID): Long = store.stored(user, journalId).revision

    override fun seedRetrospective(retrospective: JournalRetrospective, idempotencyKey: String) {
        store.putRaw(DynamoDbJournalRetrospectiveAdapter.bodyItem(user, retrospective))
        store.putRaw(DynamoDbJournalRetrospectiveAdapter.listItem(user, retrospective))
        store.putRaw(DynamoDbJournalRetrospectiveAdapter.idempotencyItem(user, idempotencyKey, retrospective))
    }

    @AfterEach
    fun everyRetrospectiveHasOneBodyOneListItemAndOneRecord() {
        val items = store.partition(user)
        fun ids(prefix: String) = items.filter { it.getValue("sk").s().startsWith(prefix) }.map { it.getValue("retrospectiveId").s() }
        val bodies = ids("RETRO#")

        assertThat(bodies).doesNotHaveDuplicates()
        assertThat(ids("RETROAT#")).containsExactlyInAnyOrderElementsOf(bodies)
        assertThat(ids("IDEM#journal.retrospective.append.v1#")).containsExactlyInAnyOrderElementsOf(bodies)
    }

    @Test
    fun appendLosesToAJournalDeleteCommittedJustBeforeItsWrite() {
        seedJournal(user, journal, 0)
        store.beforeNextWrite { transition(0, JournalLifecycleTarget.DELETED) }

        assertThat(append("k")).isEqualTo(JournalRetrospectiveAppendResult.NotFound)

        transition(1, JournalLifecycleTarget.ACTIVE)
        assertThat(port.list(user, journal, 10)).isEmpty()
    }

    @Test
    fun appendDoesNotSlipPastADeleteAndRestoreCommittedJustBeforeItsWrite() {
        seedJournal(user, journal, 0)
        store.beforeNextWrite {
            transition(0, JournalLifecycleTarget.DELETED)
            transition(1, JournalLifecycleTarget.ACTIVE)
        }

        assertThat(append("k")).isEqualTo(JournalRetrospectiveAppendResult.RevisionConflict)

        assertThat(port.list(user, journal, 10)).isEmpty()
    }

    @Test
    fun appendLosesToAnEditCommittedJustBeforeItsWrite() {
        seedJournal(user, journal, 0)
        store.beforeNextWrite { edit(0) }

        assertThat(append("k")).isEqualTo(JournalRetrospectiveAppendResult.RevisionConflict)

        assertThat(port.list(user, journal, 10)).isEmpty()
    }

    @Test
    fun journalDeleteIsNotBlockedByAnAppendCommittedJustBeforeItsWrite() {
        seedJournal(user, journal, 0)
        lateinit var result: JournalRetrospectiveAppendResult
        store.beforeNextWrite { result = append("k") }

        transition(0, JournalLifecycleTarget.DELETED)

        assertThat(result).isInstanceOf(JournalRetrospectiveAppendResult.Appended::class.java)
        assertThat(port.list(user, journal, 10)).isNull()
        transition(1, JournalLifecycleTarget.ACTIVE)
        assertThat(port.list(user, journal, 10)).hasSize(1)
    }

    @Test
    fun sameKeyLoserReadsTheWinnerCommittedJustBeforeItsWrite() {
        seedJournal(user, journal, 0)
        lateinit var winner: JournalRetrospectiveAppendResult
        store.beforeNextWrite { winner = append("k") }

        val loser = append("k")

        val stored = (winner as JournalRetrospectiveAppendResult.Appended).retrospective
        assertThat(loser).isEqualTo(JournalRetrospectiveAppendResult.Replayed(stored))
        assertThat(port.list(user, journal, 10)).containsExactly(stored)
    }

    @Test
    fun lostResponseIsReportedAsFailureAndTheCallersRetryReplaysTheStoredRecord() {
        seedJournal(user, journal, 0)
        val real = DynamoDbLocalFixture.clientForTest()
        Mockito.doAnswer { call ->
            real.transactWriteItems(call.getArgument<TransactWriteItemsRequest>(0))
            throw SdkClientException.create("response lost")
        }.`when`(store.client).transactWriteItems(any(TransactWriteItemsRequest::class.java))

        assertThatThrownBy { append("k") }.isInstanceOf(DataAccessException::class.java)

        val stored = port.list(user, journal, 10)!!.single()
        assertThat(append("k")).isEqualTo(JournalRetrospectiveAppendResult.Replayed(stored))
    }

    @Test
    fun appendLeavesEveryExistingItemUnchanged() {
        seedJournal(user, journal, 0)
        val before = store.partition(user)

        append("k")

        val after: List<Map<String, AttributeValue>> = store.partition(user)
        assertThat(after).containsAll(before).hasSize(before.size + 3)
    }

    private fun append(key: String) =
        port.append(JournalRetrospectiveAppendRequest(user, journal, UUID.randomUUID(), key, content))

    private fun transition(expected: Long, target: JournalLifecycleTarget) {
        assertThat(store.mutations.transition(JournalTransitionUnitRequest(user, journal, expected, target)))
            .isEqualTo(JournalTransitionUnitResult.Applied(expected + 1))
    }

    private fun edit(expected: Long) {
        val change = object : JournalEditChange {
            override fun expectedRevision(): Long = expected
            override fun contentFor(type: JournalType): JournalEditContent = study.copy(title = "edited")
        }
        assertThat(store.mutations.edit(JournalEditUnitRequest(user, journal, change))).isEqualTo(JournalEditUnitResult.Applied(expected + 1))
    }
}
