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
                .updateExpression("SET deletedAt = :d")
                .expressionAttributeValues(mapOf(":d" to AttributeValue.builder().s("2026-08-12T05:40:00Z").build()))
                .build(),
        )
    }

    private fun journalPk(): String =
        DynamoDbJournalIdempotencyRepositoryAdapter.partitionKey(IdentityUserId("tck-user-a").value)
}
