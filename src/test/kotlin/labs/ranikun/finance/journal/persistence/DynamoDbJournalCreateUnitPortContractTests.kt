package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalCreateUnitPort
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest
import java.time.Clock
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

    override val idempotency: JournalIdempotencyRepository
        get() = DynamoDbLocalFixture.repositoryFor(tableName)

    override fun prepareStore() {
        tableName = DynamoDbLocalFixture.newTableName()
        adapter = DynamoDbJournalCreateUnitAdapter(
            client = DynamoDbLocalFixture.clientForTest(),
            properties = JournalIdempotencyDynamoDbProperties(tableName = tableName, region = "us-east-1"),
            journalIdGenerator = ids,
            clock = Clock.systemUTC(),
        )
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
