package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalEditChange
import labs.ranikun.finance.journal.application.JournalEditContent
import labs.ranikun.finance.journal.application.JournalEditUnitRequest
import labs.ranikun.finance.journal.application.JournalEditUnitResult
import labs.ranikun.finance.journal.application.JournalLifecycleTarget
import labs.ranikun.finance.journal.application.JournalTransitionUnitRequest
import labs.ranikun.finance.journal.application.JournalTransitionUnitResult
import labs.ranikun.finance.journal.domain.JournalType
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.TransientDataAccessResourceException
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.CancellationReason
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import software.amazon.awssdk.services.dynamodb.model.TransactionInProgressException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Docker 없이 DynamoDB 변경 단위 어댑터의 요청 모양, 취소 사유 해석, 재판정 횟수를 확인한다(클라이언트는 모의 객체).
 * 실제 트랜잭션 원자성과 경합은 DynamoDB Local 공통 계약 시험에서 확인한다.
 */
class DynamoDbJournalMutationUnitAdapterMappingTests {

    private val owner = IdentityUserId("map-user")
    private val journalId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000d1")
    private val client: DynamoDbClient = Mockito.mock(DynamoDbClient::class.java)
    private val adapter = DynamoDbJournalMutationUnitAdapter(
        client,
        JournalIdempotencyDynamoDbProperties(tableName = "map-table", region = "us-east-1"),
        Clock.fixed(Instant.parse("2026-08-12T05:40:00.123456789Z"), ZoneOffset.UTC),
    )

    @Test
    fun deleteSwapsListItemsInOneTransactionGuardedByTheBody() {
        stubBodies(body(0))
        stubCommitted()

        assertThat(transition(0, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.Applied(1))

        val items = sentTransactions().single().transactItems()
        assertThat(items).hasSize(3)
        assertBodyGuard(items[0], "attribute_not_exists(#deletedAt)")
        assertThat(items[0].update().expressionAttributeValues().getValue(":deletedAt").s()).isEqualTo("2026-08-12T05:40:00.123456Z")
        assertThat(items[1].delete().key().getValue("sk").s()).isEqualTo("OCC#$OCCURRED_KEY#$journalId")
        val deletedItem = items[2].put().item()
        assertThat(deletedItem.getValue("sk").s()).isEqualTo("DEL#$DELETED_KEY#$journalId")
        assertThat(deletedItem.keys).containsExactlyInAnyOrder("pk", "sk", "journalId", "type", "revision", "deletedAt")
        assertThat(deletedItem.getValue("revision").n()).isEqualTo("1")
        assertThat(deletedItem.getValue("deletedAt").s()).isEqualTo("2026-08-12T05:40:00.123456Z")
    }

    @Test
    fun restoreRebuildsTheActiveListItemAndRemovesTheDeletedOne() {
        stubBodies(body(1, deletedAt = "2026-08-12T05:40:00.123456Z"))
        stubCommitted()

        assertThat(transition(1, JournalLifecycleTarget.ACTIVE)).isEqualTo(JournalTransitionUnitResult.Applied(2))

        val items = sentTransactions().single().transactItems()
        assertThat(items).hasSize(3)
        assertBodyGuard(items[0], "attribute_exists(#deletedAt)")
        assertThat(items[0].update().updateExpression()).endsWith(" REMOVE #deletedAt")
        assertThat(items[1].delete().key().getValue("sk").s()).isEqualTo("DEL#$DELETED_KEY#$journalId")
        assertThat(items[2].put().item().mapValues { it.value.s() }).isEqualTo(
            mapOf("pk" to "USER#map-user", "sk" to "OCC#$OCCURRED_KEY#$journalId", "journalId" to journalId.toString(), "type" to "study"),
        )
    }

    @Test
    fun editTouchesOnlyTheBodyBecauseListKeysCannotChange() {
        stubBodies(body(0))
        stubCommitted()

        assertThat(edit(0)).isEqualTo(JournalEditUnitResult.Applied(1))

        assertBodyGuard(sentTransactions().single().transactItems().single(), "attribute_not_exists(#deletedAt)")
    }

    @Test
    fun conflictWithoutAVisibleChangeIsRetriedWithANewToken() {
        stubBodies(body(0))
        Mockito.`when`(client.transactWriteItems(any(TransactWriteItemsRequest::class.java)))
            .thenThrow(cancelled("None", "TransactionConflict", "None"))
            .thenReturn(TransactWriteItemsResponse.builder().build())

        assertThat(transition(0, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.Applied(1))

        // 취소된 트랜잭션과 같은 토큰을 다시 쓰면 재판정한 새 내용과 어긋날 수 있다.
        assertThat(sentTransactions().map { it.clientRequestToken() }).doesNotContainNull().doesNotHaveDuplicates().hasSize(2)
    }

    @Test
    fun losingToAnotherWriteIsJudgedAgainFromTheLatestBody() {
        stubBodies(body(0), body(1))
        stubCancelled("ConditionalCheckFailed", "None", "None")
        assertThat(edit(0)).isEqualTo(JournalEditUnitResult.RevisionConflict)

        stubBodies(body(0), body(1, deletedAt = "2026-08-12T05:39:00.000000Z"))
        assertThat(edit(0)).isEqualTo(JournalEditUnitResult.NotFound)

        stubBodies(body(0), body(1, deletedAt = "2026-08-12T05:39:00.000000Z"))
        assertThat(transition(0, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.AlreadyInState(1))
    }

    @Test
    fun endlessConflictStopsAsTransientAfterABoundedNumberOfAttempts() {
        stubBodies(body(0))
        stubCancelled("TransactionConflict", "None", "None")

        assertThatThrownBy { transition(0, JournalLifecycleTarget.DELETED) }.isInstanceOf(TransientDataAccessResourceException::class.java)

        assertThat(sentTransactions()).hasSize(DynamoDbConflictRetry.MAX_ATTEMPTS)
    }

    @Test
    fun otherCancellationsAreClassifiedWithoutRetry() {
        stubBodies(body(0))

        // 조건은 본문에만 걸므로 다른 항목의 조건 실패는 경합이 아니다.
        stubCancelled("None", "None", "ConditionalCheckFailed")
        assertThatThrownBy { transition(0, JournalLifecycleTarget.DELETED) }.isInstanceOf(DataAccessResourceFailureException::class.java)
        stubCancelled("ValidationError", "None", "None")
        assertThatThrownBy { edit(0) }.isInstanceOf(DataAccessResourceFailureException::class.java)

        assertThat(sentTransactions()).hasSize(2)
    }

    @Test
    fun endlessThrottlingStopsAsTransientAfterABoundedNumberOfAttempts() {
        stubBodies(body(0))
        stubCancelled("None", "ThrottlingError", "None")

        assertThatThrownBy { transition(0, JournalLifecycleTarget.DELETED) }.isInstanceOf(TransientDataAccessResourceException::class.java)

        assertThat(sentTransactions()).hasSize(1 + DynamoDbThrottleRetry.MAX_RETRIES)
    }

    @Test
    fun unknownOutcomeIsNotRetriedAndTheCallersRetryConfirmsTheAppliedState() {
        stubBodies(body(0))
        Mockito.`when`(client.transactWriteItems(any(TransactWriteItemsRequest::class.java)))
            .thenThrow(SdkClientException.create("secret-content"))
            .thenThrow(TransactionInProgressException.builder().message("secret-content").build())

        assertThatThrownBy { transition(0, JournalLifecycleTarget.DELETED) }
            .isInstanceOf(DataAccessResourceFailureException::class.java)
            .hasNoCause()
            .hasMessageNotContaining("secret-content")
        assertThatThrownBy { transition(0, JournalLifecycleTarget.DELETED) }
            .isInstanceOf(TransientDataAccessResourceException::class.java)
            .hasNoCause()

        // 응답만 유실되고 실제로는 적용됐던 경우다.
        stubBodies(body(1, deletedAt = "2026-08-12T05:40:00.123456Z"))
        assertThat(transition(0, JournalLifecycleTarget.DELETED)).isEqualTo(JournalTransitionUnitResult.AlreadyInState(1))
        assertThat(sentTransactions()).hasSize(2)
    }

    private fun assertBodyGuard(item: TransactWriteItem, stateCondition: String) {
        assertThat(item.update().key().getValue("sk").s()).isEqualTo("JOURNAL#$journalId")
        assertThat(item.update().conditionExpression()).isEqualTo("#revision = :expected AND $stateCondition")
    }

    private fun transition(expected: Long, target: JournalLifecycleTarget) =
        adapter.transition(JournalTransitionUnitRequest(owner, journalId, expected, target))

    private fun edit(expected: Long) = adapter.edit(
        JournalEditUnitRequest(
            owner,
            journalId,
            object : JournalEditChange {
                override fun expectedRevision(): Long = expected
                override fun contentFor(type: JournalType): JournalEditContent = JournalEditContent.Study("t", "k", emptyList())
            },
        ),
    )

    private fun body(revision: Long, deletedAt: String? = null): Map<String, AttributeValue> = mapOf(
        "journalId" to s(journalId.toString()),
        "type" to s("study"),
        "occurredAt" to s(OCCURRED_KEY),
        "revision" to AttributeValue.builder().n(revision.toString()).build(),
    ) + listOfNotNull(deletedAt?.let { "deletedAt" to s(it) })

    private fun stubBodies(first: Map<String, AttributeValue>, vararg next: Map<String, AttributeValue>) {
        val responses = next.map { GetItemResponse.builder().item(it).build() }.toTypedArray()
        Mockito.`when`(client.getItem(any(GetItemRequest::class.java)))
            .thenReturn(GetItemResponse.builder().item(first).build(), *responses)
    }

    private fun stubCommitted() {
        Mockito.`when`(client.transactWriteItems(any(TransactWriteItemsRequest::class.java)))
            .thenReturn(TransactWriteItemsResponse.builder().build())
    }

    /** 이미 예외를 던지게 만든 모의 객체도 다시 설정할 수 있도록 doThrow를 쓴다. */
    private fun stubCancelled(vararg codes: String) {
        Mockito.doThrow(cancelled(*codes)).`when`(client).transactWriteItems(any(TransactWriteItemsRequest::class.java))
    }

    private fun cancelled(vararg codes: String): TransactionCanceledException {
        val reasons = codes.map { CancellationReason.builder().code(it).build() }
        return TransactionCanceledException.builder().message("cancelled").cancellationReasons(reasons).build() as TransactionCanceledException
    }

    private fun sentTransactions(): List<TransactWriteItemsRequest> {
        val captor = ArgumentCaptor.forClass(TransactWriteItemsRequest::class.java)
        Mockito.verify(client, Mockito.atLeastOnce()).transactWriteItems(captor.capture())
        return captor.allValues
    }

    private fun s(value: String): AttributeValue = AttributeValue.builder().s(value).build()

    private companion object {
        /** 2026-08-12T05:30:00Z */
        const val OCCURRED_KEY = "10001786512600000000"

        /** 2026-08-12T05:40:00.123456Z */
        const val DELETED_KEY = "10001786513200123456"
    }
}
