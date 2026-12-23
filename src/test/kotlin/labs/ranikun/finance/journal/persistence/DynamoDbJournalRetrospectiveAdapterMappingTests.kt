package labs.ranikun.finance.journal.persistence

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalRetrospective
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendRequest
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendResult
import labs.ranikun.finance.journal.application.RetrospectiveContent
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.TransientDataAccessResourceException
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse
import software.amazon.awssdk.services.dynamodb.model.CancellationReason
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import software.amazon.awssdk.services.dynamodb.model.QueryRequest
import software.amazon.awssdk.services.dynamodb.model.QueryResponse
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import software.amazon.awssdk.services.dynamodb.model.TransactionInProgressException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Docker 없이 DynamoDB 회고 어댑터의 항목 모양, 취소 사유 해석, 재시도 횟수를 확인한다(클라이언트는 모의 객체).
 * DynamoDB Local은 `TransactionConflict`를 내지 않으므로 충돌 재시도는 여기서만 확인된다.
 */
class DynamoDbJournalRetrospectiveAdapterMappingTests {

    private val owner = IdentityUserId("map-user")
    private val journalId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000d1")
    private val retrospectiveId = UUID.fromString("f190e8f0-8a00-4000-8000-0000000000aa")
    private val content = RetrospectiveContent(3, "secret-content", "관찰", null, null)
    private val client: DynamoDbClient = Mockito.mock(DynamoDbClient::class.java)
    private val items = HashMap<String, Map<String, AttributeValue>>()
    private val registry = SimpleMeterRegistry()
    private val adapter = DynamoDbJournalRetrospectiveAdapter(
        client,
        JournalIdempotencyDynamoDbProperties(tableName = TABLE, region = "us-east-1"),
        Clock.fixed(Instant.parse("2026-08-12T05:40:00.123456789Z"), ZoneOffset.UTC),
        DynamoDbJournalMetrics(registry),
    )

    init {
        Mockito.`when`(client.getItem(any(GetItemRequest::class.java))).thenAnswer { call ->
            GetItemResponse.builder().item(items[call.getArgument<GetItemRequest>(0).key().getValue("sk").s()]).build()
        }
        items["JOURNAL#$journalId"] = mapOf("revision" to AttributeValue.builder().n("3").build())
    }

    @Test
    fun appendWritesThreeItemsAndOnlyChecksTheJournal() {
        stubCommitted()

        val result = append() as JournalRetrospectiveAppendResult.Appended

        assertThat(result.retrospective.createdAt).isEqualTo(Instant.parse("2026-08-12T05:40:00.123456Z"))
        val sent = sentTransactions().single().transactItems()
        assertThat(sent).hasSize(4)
        val check = sent[0].conditionCheck()
        assertThat(check.key().mapValues { it.value.s() }).isEqualTo(mapOf("pk" to "USER#map-user", "sk" to "JOURNAL#$journalId"))
        assertThat(check.conditionExpression()).isEqualTo("#revision = :expected AND attribute_not_exists(#deletedAt)")
        assertThat(check.expressionAttributeValues().getValue(":expected").n()).isEqualTo("3")

        val puts = sent.drop(1).map { it.put() }
        assertThat(puts).allMatch { it.conditionExpression() == "attribute_not_exists(pk)" && it.item().getValue("pk").s() == "USER#map-user" }
        assertThat(puts.map { it.item().getValue("sk").s() }).containsExactly(
            "IDEM#journal.retrospective.append.v1#$journalId#key%23%25",
            "RETRO#$journalId#$retrospectiveId",
            "RETROAT#$journalId#$CREATED_KEY#$retrospectiveId",
        )
        assertThat(puts[0].item().keys).containsExactlyInAnyOrder(
            "pk", "sk", "identityUserId", "operation", "idempotencyKey", "journalId", "retrospectiveId", "createdAt",
        )
        assertThat(puts[1].item().keys).containsExactlyInAnyOrder(
            "pk", "sk", "retrospectiveId", "journalId", "createdAt", "sourceRevision", "body", "outcomeObservation",
        )
        // 목록 항목에는 회고 내용을 두지 않는다.
        assertThat(puts[2].item().keys).containsExactlyInAnyOrder("pk", "sk", "retrospectiveId")
    }

    @Test
    fun conflictsWithOtherAppendsAreRetriedWithANewTokenUntilStored() {
        Mockito.`when`(client.transactWriteItems(any(TransactWriteItemsRequest::class.java)))
            .thenThrow(cancelled("TransactionConflict", "None", "None", "None"))
            .thenThrow(cancelled("TransactionConflict", "None", "None", "None"))
            .thenReturn(TransactWriteItemsResponse.builder().build())

        assertThat(append()).isInstanceOf(JournalRetrospectiveAppendResult.Appended::class.java)

        assertThat(sentTransactions().map { it.clientRequestToken() }).doesNotContainNull().doesNotHaveDuplicates().hasSize(3)
    }

    @Test
    fun endlessConflictStopsAsTransientAfterABoundedNumberOfAttempts() {
        stubFailure(cancelled("TransactionConflict", "None", "None", "None"))

        assertThatThrownBy { append() }.isInstanceOf(TransientDataAccessResourceException::class.java)

        assertThat(sentTransactions()).hasSize(DynamoDbConflictRetry.MAX_ATTEMPTS)
    }

    @Test
    fun otherCancellationsAreClassifiedWithoutRetry() {
        stubFailure(cancelled("None", "None", "ConditionalCheckFailed", "None"))
        assertThatThrownBy { append() }.isInstanceOf(DataIntegrityViolationException::class.java)
        stubFailure(cancelled("None", "ValidationError", "None", "None"))
        assertThatThrownBy { append() }.isInstanceOf(DataAccessResourceFailureException::class.java)

        assertThat(sentTransactions()).hasSize(2)
    }

    @Test
    fun throttledAppendIsSentAgainAsANewTransaction() {
        Mockito.`when`(client.transactWriteItems(any(TransactWriteItemsRequest::class.java)))
            .thenThrow(cancelled("None", "ThrottlingError", "None", "None"))
            .thenReturn(TransactWriteItemsResponse.builder().build())

        assertThat(append()).isInstanceOf(JournalRetrospectiveAppendResult.Appended::class.java)
        assertThat(sentTransactions().map { it.clientRequestToken() }.toSet()).hasSize(2)
        assertThat(registry.throttleCounts("append")).containsExactly(1.0, 1.0, 0.0)
    }

    /** 스로틀을 기다리는 사이 저널이 바뀌었으면 옛 리비전으로 다시 쓰지 않는다. */
    @Test
    fun throttledAppendIsJudgedAgainFromTheStoredState() {
        Mockito.`when`(client.transactWriteItems(any(TransactWriteItemsRequest::class.java))).thenAnswer {
            items["JOURNAL#$journalId"] = mapOf("revision" to AttributeValue.builder().n("4").build())
            throw cancelled("ThrottlingError", "None", "None", "None")
        }

        assertThat(append()).isEqualTo(JournalRetrospectiveAppendResult.RevisionConflict)
        assertThat(sentTransactions()).hasSize(1)
    }

    @Test
    fun unknownOutcomeIsNeverReportedAsAppendedOrReplayed() {
        for (failure in listOf(
            SdkClientException.create("secret-content"),
            TransactionInProgressException.builder().message("secret-content").build(),
        )) {
            stubFailure(failure)
            assertThatThrownBy { append() }
                .isInstanceOf(org.springframework.dao.DataAccessException::class.java)
                .hasNoCause()
                .hasMessageNotContaining("secret-content")
        }

        // 결과를 모르는 쓰기를 어댑터가 스스로 다시 보내지 않는다.
        assertThat(sentTransactions()).hasSize(2)
    }

    @Test
    fun recordWithoutItsBodyFailsInsteadOfAppendingAgain() {
        items["IDEM#journal.retrospective.append.v1#$journalId#key%23%25"] = mapOf("retrospectiveId" to s(retrospectiveId.toString()))

        assertThat(orphans("append")).isZero()
        assertThatThrownBy { append() }.isInstanceOf(IllegalStateException::class.java).hasMessageNotContaining("secret-content")
        assertThat(orphans("append")).isEqualTo(1.0)

        Mockito.verify(client, Mockito.never()).transactWriteItems(any(TransactWriteItemsRequest::class.java))
    }

    @Test
    fun listReadsEveryIndexPageAndRetriesUnprocessedBodies() {
        val older = stored("10000000-0000-4000-8000-000000000001", 1)
        val newer = stored("10000000-0000-4000-8000-000000000002", 2)
        Mockito.`when`(client.query(any(QueryRequest::class.java))).thenReturn(
            QueryResponse.builder().items(indexItem(newer)).lastEvaluatedKey(mapOf("pk" to s("next"))).build(),
            QueryResponse.builder().items(indexItem(older)).build(),
        )
        // 첫 응답은 한 건만 처리하고 나머지를 UnprocessedKeys로 돌려준다.
        Mockito.`when`(client.batchGetItem(any(BatchGetItemRequest::class.java))).thenAnswer { call ->
            val requested = call.getArgument<BatchGetItemRequest>(0).requestItems().getValue(TABLE)
            val done = requested.keys().last()
            val body = listOf(older, newer).map { DynamoDbJournalRetrospectiveAdapter.bodyItem(owner, it) }
                .single { it.getValue("sk") == done.getValue("sk") }
            val rest = requested.keys().dropLast(1)
            val response = BatchGetItemResponse.builder().responses(mapOf(TABLE to listOf(body)))
            if (rest.isNotEmpty()) response.unprocessedKeys(mapOf(TABLE to requested.toBuilder().keys(rest).build()))
            response.build()
        }

        assertThat(adapter.list(owner, journalId, 10)).containsExactly(newer, older)
        assertThat(registry.throttleCounts("retrospective_list")).containsExactly(1.0, 1.0, 0.0)
    }

    @Test
    fun listNeverReturnsAPartialResult() {
        val item = stored("10000000-0000-4000-8000-000000000001", 1)
        Mockito.`when`(client.query(any(QueryRequest::class.java))).thenReturn(QueryResponse.builder().items(indexItem(item)).build())
        Mockito.`when`(client.batchGetItem(any(BatchGetItemRequest::class.java))).thenAnswer { call ->
            BatchGetItemResponse.builder().unprocessedKeys(call.getArgument<BatchGetItemRequest>(0).requestItems()).build()
        }
        val unread = registry.get("ranikun.dynamodb.batch.exhausted").tag("operation", "retrospective_list").counter()
        assertThat(unread.count()).isZero()
        assertThatThrownBy { adapter.list(owner, journalId, 10) }.isInstanceOf(TransientDataAccessResourceException::class.java)
        assertThat(unread.count()).isEqualTo(1.0)
        assertThat(registry.throttleCounts("retrospective_list")).containsExactly(DynamoDbConflictRetry.MAX_ATTEMPTS - 1.0, 0.0, 1.0)

        Mockito.doReturn(BatchGetItemResponse.builder().build()).`when`(client).batchGetItem(any(BatchGetItemRequest::class.java))
        assertThat(orphans("retrospective_list")).isZero()
        assertThatThrownBy { adapter.list(owner, journalId, 10) }.isInstanceOf(IllegalStateException::class.java)
        assertThat(orphans("retrospective_list")).isEqualTo(1.0)
        assertThat(orphans("append")).isZero()
    }

    private fun orphans(operation: String) =
        registry.get("ranikun.journal.idempotency.orphans").tag("operation", operation).counter().count()

    private fun append() = adapter.append(JournalRetrospectiveAppendRequest(owner, journalId, retrospectiveId, "key#%", content))

    private fun stored(id: String, second: Long) =
        JournalRetrospective(UUID.fromString(id), journalId, Instant.ofEpochSecond(1_786_512_600 + second), content)

    private fun indexItem(retrospective: JournalRetrospective) = DynamoDbJournalRetrospectiveAdapter.listItem(owner, retrospective)

    private fun stubCommitted() {
        Mockito.`when`(client.transactWriteItems(any(TransactWriteItemsRequest::class.java)))
            .thenReturn(TransactWriteItemsResponse.builder().build())
    }

    private fun stubFailure(failure: Throwable) {
        Mockito.doThrow(failure).`when`(client).transactWriteItems(any(TransactWriteItemsRequest::class.java))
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
        const val TABLE = "map-table"

        /** 2026-08-12T05:40:00.123456Z */
        const val CREATED_KEY = "10001786513200123456"
    }
}
