package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalCreateUnitPort
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest
import labs.ranikun.finance.journal.application.JOURNAL_CREATE_OPERATION
import org.mockito.ArgumentMatchers
import org.mockito.Mockito
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import java.time.Clock
import java.time.LocalDateTime
import labs.ranikun.finance.journal.application.JournalCreateCommand
import labs.ranikun.finance.journal.application.JournalCreateUnitRequest
import labs.ranikun.finance.journal.application.ResolvedJournalTime
import labs.ranikun.finance.journal.domain.JournalAction
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * DynamoDB Local(Testcontainers)에서 [JournalCreateUnitPortContractTests]를 돌린다. Docker가 없으면 시험이 실패한다(건너뛰지 않는다).
 */
class DynamoDbJournalCreateUnitPortContractTests : JournalCreateUnitPortContractTests() {

    private var tableName: String = ""
    private var idSource: () -> UUID = { UUID.randomUUID() }

    private val ids = object : JournalIdGenerator {
        override fun generate(): UUID = idSource()
    }

    override val port: JournalCreateUnitPort
        get() = adapter
    private lateinit var adapter: DynamoDbJournalCreateUnitAdapter
    private lateinit var clientSpy: DynamoDbClient

    override val idempotency: JournalIdempotencyRepository
        get() = DynamoDbLocalFixture.repositoryFor(tableName)

    override fun prepareStore() {
        tableName = DynamoDbLocalFixture.newTableName()
        clientSpy = Mockito.spy(DynamoDbLocalFixture.clientForTest())
        adapter = DynamoDbJournalCreateUnitAdapter(
            client = clientSpy,
            properties = JournalIdempotencyDynamoDbProperties(tableName = tableName, region = "us-east-1"),
            journalIdGenerator = ids,
            clock = Clock.systemUTC(),
        )
    }

    /** 기록 조건 실패는 실제 취소 사유로 판정되어 namespace 유일 위반 예외가 된다(서비스가 복구 경로를 탄다). */
    override val recordFailureType: Class<out Throwable>
        get() = JournalIdempotencyNamespaceViolationException::class.java

    override fun failNextRecordWrite(owner: IdentityUserId, idempotencyKey: String) {
        // 같은 키의 기록을 미리 넣는다. 그런데 사전 조회만 빈 결과로 주입해, 쓰기 단계에서 DynamoDB Local이
        // 기록 조건 실패로 트랜잭션을 실제로 취소하게 만든다. 본문은 쓰이지 않아야 한다.
        DynamoDbLocalFixture.repositoryFor(tableName).save(
            owner, JOURNAL_CREATE_OPERATION, idempotencyKey, "v1:sha256:" + "e".repeat(64), UUID.randomUUID(), Instant.now(),
        )
        Mockito.doReturn(GetItemResponse.builder().build())
            .doCallRealMethod()
            .`when`(clientSpy).getItem(ArgumentMatchers.any(GetItemRequest::class.java))
    }

    override fun setJournalIdSource(next: () -> UUID) {
        idSource = next
    }

    override fun journalBodyExists(journalId: UUID): Boolean =
        DynamoDbLocalFixture.rawItem(tableName, journalPk(), "JOURNAL#$journalId").isNotEmpty()

    override fun markDeleted(journalId: UUID) {
        DynamoDbLocalFixture.clientForTest().updateItem(
            UpdateItemRequest.builder()
                .tableName(tableName)
                .key(
                    mapOf(
                        "pk" to AttributeValue.builder().s(journalPk()).build(),
                        "sk" to AttributeValue.builder().s("JOURNAL#$journalId").build(),
                    ),
                )
                .updateExpression("SET deletedAt = :d, revision = revision + :one")
                .expressionAttributeValues(
                    mapOf(
                        ":d" to AttributeValue.builder().s("2026-08-12T05:40:00Z").build(),
                        ":one" to AttributeValue.builder().n("1").build(),
                    ),
                )
                .build(),
        )
    }

    private fun journalPk(): String =
        DynamoDbJournalIdempotencyRepositoryAdapter.partitionKey(IdentityUserId("tck-user-a").value)

    @Test
    fun failedRecordWriteLeavesNoListItemEither() {
        // 기록 쪽 실패 때 목록 항목도 없어야 한다(셋이 함께 취소된다).
        val owner = IdentityUserId("tck-user-a")
        val id = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000f1")
        val occurredAt = Instant.parse("2026-08-12T05:30:00Z")
        setJournalIdSource { id }
        failNextRecordWrite(owner, "tck-list-half")

        assertThatThrownBy {
            adapter.create(
                JournalCreateUnitRequest(
                    owner = owner,
                    idempotencyKey = "tck-list-half",
                    requestFingerprint = "v1:sha256:" + "a".repeat(64),
                    command = JournalCreateCommand.Investment(
                        assetName = "ETF",
                        action = JournalAction.BUY,
                        reasoning = "thesis",
                        emotion = null,
                        occurredAt = ResolvedJournalTime(
                            occurredAt = occurredAt,
                            occurredLocalAt = LocalDateTime.of(2026, 8, 12, 14, 30),
                            occurredTimeZone = "Asia/Seoul",
                        ),
                    ),
                ),
            )
        }.isInstanceOf(RuntimeException::class.java)

        val listKey = DynamoDbJournalCreateUnitAdapter.listKey(owner, occurredAt, id)
        assertThat(DynamoDbLocalFixture.rawItem(tableName, listKey.getValue("pk").s(), listKey.getValue("sk").s())).isEmpty()
    }
}
