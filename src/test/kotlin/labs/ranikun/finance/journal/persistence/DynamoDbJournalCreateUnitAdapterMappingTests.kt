package labs.ranikun.finance.journal.persistence

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalCreateCommand
import labs.ranikun.finance.journal.application.JournalCreateUnitRequest
import labs.ranikun.finance.journal.application.JournalCreateUnitResult
import labs.ranikun.finance.journal.application.JournalDeletedException
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.application.ResolvedJournalTime
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.TransientDataAccessResourceException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.CancellationReason
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Docker 없이 DynamoDB 생성 단위 어댑터의 취소 사유 해석과 재생 판정을 확인한다(클라이언트는 모의 객체).
 * 실제 트랜잭션 원자성은 DynamoDB Local 공통 계약 시험에서 확인한다.
 */
class DynamoDbJournalCreateUnitAdapterMappingTests {

    private val owner = IdentityUserId("map-user")
    private val journalId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000d1")
    private val fingerprint = "v1:sha256:" + "c".repeat(64)
    private val tableName = "map-table"
    private val client: DynamoDbClient = Mockito.mock(DynamoDbClient::class.java)
    private val generator = object : JournalIdGenerator {
        override fun generate(): UUID = journalId
    }
    private val registry = SimpleMeterRegistry()
    private val adapter = DynamoDbJournalCreateUnitAdapter(
        client,
        JournalIdempotencyDynamoDbProperties(tableName = tableName, region = "us-east-1"),
        generator,
        Clock.fixed(Instant.parse("2026-08-12T05:31:00Z"), ZoneOffset.UTC),
        DynamoDbJournalMetrics(registry),
    )

    @Test
    fun successfulCreateSendsOneTransactionWithBodyAndRecordGuardedByNotExists() {
        stubGetItem(null)
        Mockito.`when`(client.transactWriteItems(any(TransactWriteItemsRequest::class.java)))
            .thenReturn(TransactWriteItemsResponse.builder().build())

        val result = adapter.create(request("map-create", fingerprint))

        assertThat(result).isEqualTo(JournalCreateUnitResult.Created(journalId))
        val captor = ArgumentCaptor.forClass(TransactWriteItemsRequest::class.java)
        Mockito.verify(client).transactWriteItems(captor.capture())
        val items = captor.value.transactItems()
        assertThat(items).hasSize(3)
        items.forEach { item ->
            assertThat(item.put().tableName()).isEqualTo(tableName)
            assertThat(item.put().conditionExpression()).isEqualTo("attribute_not_exists(#pk)")
        }
        assertThat(items[0].put().item()["sk"]!!.s()).isEqualTo("JOURNAL#" + journalId)
        // 저장 형식 고정: 유형은 wireValue, 시각은 고정 자릿수 문자열.
        assertThat(items[0].put().item()["type"]!!.s()).isEqualTo("study")
        assertThat(items[0].put().item()["occurredAt"]!!.s()).isEqualTo("10001786512600000000")
        assertThat(items[0].put().item()["occurredLocalAt"]!!.s()).isEqualTo("10001786545000000000")
        assertThat(items[1].put().item()["sk"]!!.s()).startsWith("IDEM#journal.create.v1#")
        // 목록 항목: 같은 파티션, 발생 시각 고정 자릿수 키, type은 wireValue.
        assertThat(items[2].put().item()["sk"]!!.s()).isEqualTo("OCC#10001786512600000000#" + journalId)
        assertThat(items[2].put().item()["type"]!!.s()).isEqualTo("study")
    }

    @Test
    fun recordConditionFailureMeansNamespaceLoserForServiceRecovery() {
        stubGetItem(null)
        stubCancelled("None", "ConditionalCheckFailed")

        assertThatThrownBy { adapter.create(request("map-loser", fingerprint)) }
            .isInstanceOf(JournalIdempotencyNamespaceViolationException::class.java)
    }

    @Test
    fun bodyConditionFailureIsCollisionAndIsNotMistakenForNamespaceLoser() {
        stubGetItem(null)
        stubCancelled("ConditionalCheckFailed", "None")

        assertThatThrownBy { adapter.create(request("map-collision", fingerprint)) }
            .isInstanceOf(IllegalStateException::class.java)
            .isNotInstanceOf(JournalIdempotencyNamespaceViolationException::class.java)
    }

    @Test
    fun transactionConflictWithoutVisibleWinnerIsRetryableTransient() {
        // 첫 조회(쓰기 전)는 비어 있고, 취소 뒤 재조회도 비어 있다.
        Mockito.`when`(client.getItem(any(GetItemRequest::class.java)))
            .thenReturn(GetItemResponse.builder().build())
        stubCancelled("None", "TransactionConflict")

        val lost = registry.get("ranikun.dynamodb.conflict.exhausted").tag("operation", "create").counter()
        assertThat(lost.count()).isZero()
        assertThatThrownBy { adapter.create(request("map-conflict", fingerprint)) }
            .isInstanceOf(TransientDataAccessResourceException::class.java)
        assertThat(lost.count()).isEqualTo(1.0)
    }

    @Test
    fun transactionConflictWithVisibleWinnerIsLoserForServiceRecovery() {
        Mockito.`when`(client.getItem(any(GetItemRequest::class.java)))
            .thenReturn(GetItemResponse.builder().build(), GetItemResponse.builder().item(recordItem(fingerprint)).build())
        stubCancelled("None", "TransactionConflict")

        assertThatThrownBy { adapter.create(request("map-conflict-visible", fingerprint)) }
            .isInstanceOf(JournalIdempotencyNamespaceViolationException::class.java)
    }

    @Test
    fun throttlingIsTransientAndUnknownCancellationIsPermanentFailure() {
        stubGetItem(null)
        stubCancelled("ThrottlingError", "None")
        assertThatThrownBy { adapter.create(request("map-throttle", fingerprint)) }
            .isInstanceOf(TransientDataAccessResourceException::class.java)

        stubGetItem(null)
        stubCancelled("None", "None")
        assertThatThrownBy { adapter.create(request("map-unknown", fingerprint)) }
            .isInstanceOf(DataAccessResourceFailureException::class.java)
    }

    @Test
    fun throttledCreateIsSentAgainAndSucceeds() {
        stubGetItem(null)
        Mockito.`when`(client.transactWriteItems(any(TransactWriteItemsRequest::class.java)))
            .thenThrow(throttled())
            .thenReturn(TransactWriteItemsResponse.builder().build())

        assertThat(adapter.create(request("map-throttle-once", fingerprint))).isEqualTo(JournalCreateUnitResult.Created(journalId))
        assertThat(registry.throttleCounts("create")).containsExactly(1.0, 1.0, 0.0)
        Mockito.verify(client, Mockito.times(2)).transactWriteItems(any(TransactWriteItemsRequest::class.java))
    }

    /** 스로틀을 기다리는 사이 같은 멱등 키의 다른 전송이 저장됐으면 새로 만들지 않고 그 저널을 돌려준다. */
    @Test
    fun throttledCreateReplaysTheRecordStoredWhileWaiting() {
        val stored = GetItemResponse.builder().item(recordItem(fingerprint)).build()
        Mockito.`when`(client.getItem(any(GetItemRequest::class.java))).thenReturn(GetItemResponse.builder().build(), stored)
        Mockito.`when`(client.transactWriteItems(any(TransactWriteItemsRequest::class.java))).thenThrow(throttled())

        assertThat(adapter.create(request("map-throttle-replay", fingerprint))).isInstanceOf(JournalCreateUnitResult.Replayed::class.java)
        Mockito.verify(client, Mockito.times(1)).transactWriteItems(any(TransactWriteItemsRequest::class.java))
    }

    private fun throttled() = TransactionCanceledException.builder()
        .cancellationReasons(CancellationReason.builder().code("ThrottlingError").build()).build()

    @Test
    fun replayOfDeletedBodyThrowsJournalDeleted() {
        Mockito.`when`(client.getItem(any(GetItemRequest::class.java)))
            .thenReturn(
                GetItemResponse.builder().item(recordItem(fingerprint)).build(),
                GetItemResponse.builder().item(
                    mapOf(
                        "journalId" to s(journalId.toString()),
                        "deletedAt" to s("2026-08-12T05:40:00Z"),
                        "revision" to AttributeValue.builder().n("3").build(),
                    ),
                ).build(),
            )

        assertThatThrownBy { adapter.create(request("map-deleted", fingerprint)) }
            .isInstanceOf(JournalDeletedException::class.java)
        Mockito.verify(client, Mockito.never()).transactWriteItems(any(TransactWriteItemsRequest::class.java))
    }

    @Test
    fun sameFingerprintReplaysAndDifferentFingerprintConflictsWithoutWriting() {
        Mockito.`when`(client.getItem(any(GetItemRequest::class.java)))
            .thenReturn(
                GetItemResponse.builder().item(recordItem(fingerprint)).build(),
                GetItemResponse.builder().item(
                    mapOf(
                        "journalId" to s(journalId.toString()),
                        "revision" to AttributeValue.builder().n("0").build(),
                    ),
                ).build(),
                GetItemResponse.builder().item(recordItem(fingerprint)).build(),
            )

        assertThat(adapter.create(request("map-replay", fingerprint))).isEqualTo(JournalCreateUnitResult.Replayed(journalId))
        assertThat(adapter.create(request("map-replay", "v1:sha256:" + "d".repeat(64)))).isEqualTo(JournalCreateUnitResult.Conflict)
        Mockito.verify(client, Mockito.never()).transactWriteItems(any(TransactWriteItemsRequest::class.java))
    }

    private fun request(key: String, requestFingerprint: String) = JournalCreateUnitRequest(
        owner = owner,
        idempotencyKey = key,
        requestFingerprint = requestFingerprint,
        command = JournalCreateCommand.Study(
            title = "title",
            keyContent = "content",
            openQuestions = listOf("q1"),
            occurredAt = ResolvedJournalTime(
                occurredAt = Instant.parse("2026-08-12T05:30:00Z"),
                occurredLocalAt = LocalDateTime.of(2026, 8, 12, 14, 30),
                occurredTimeZone = "Asia/Seoul",
            ),
        ),
    )

    private fun stubGetItem(item: Map<String, AttributeValue>?) {
        Mockito.`when`(client.getItem(any(GetItemRequest::class.java)))
            .thenReturn(GetItemResponse.builder().item(item ?: emptyMap()).build())
    }

    private fun stubCancelled(bodyCode: String, recordCode: String) {
        val exception = TransactionCanceledException.builder()
            .message("cancelled")
            .cancellationReasons(
                CancellationReason.builder().code(bodyCode).build(),
                CancellationReason.builder().code(recordCode).build(),
            )
            .build()
        Mockito.`when`(client.transactWriteItems(any(TransactWriteItemsRequest::class.java))).thenThrow(exception)
    }

    private fun recordItem(fingerprint: String): Map<String, AttributeValue> = mapOf(
        "requestFingerprint" to s(fingerprint),
        "journalId" to s(journalId.toString()),
    )

    private fun s(value: String): AttributeValue = AttributeValue.builder().s(value).build()
}
