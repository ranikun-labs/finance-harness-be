package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalCreateCommand
import labs.ranikun.finance.journal.application.JournalCreateUnitRequest
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.application.JournalReadStore
import labs.ranikun.finance.journal.application.ResolvedJournalTime
import labs.ranikun.finance.journal.domain.JournalAction
import org.junit.jupiter.api.BeforeEach
import org.mockito.Mockito
import org.springframework.mock.env.MockEnvironment
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * DynamoDB Local(Testcontainers)에서 [JournalReadStoreContractTests]를 돌린다. Docker가 없으면 시험이 실패한다.
 * 시드는 실제 생성 어댑터로 저장해 "생성 직후 목록 노출"도 같은 경로로 확인한다. 삭제는 본문에 deletedAt을 직접 쓴다.
 */
class DynamoDbJournalReadStoreContractTests : JournalReadStoreContractTests() {

    private lateinit var tableName: String
    private lateinit var client: DynamoDbClient
    private lateinit var properties: JournalIdempotencyDynamoDbProperties
    private lateinit var createAdapter: DynamoDbJournalCreateUnitAdapter
    private lateinit var readStore: DynamoDbJournalReadStore
    private val owners = HashMap<UUID, String>()
    private var nextId: UUID = UUID.randomUUID()

    private val ids = object : JournalIdGenerator {
        override fun generate(): UUID = nextId
    }

    override val store: JournalReadStore
        get() = readStore

    @BeforeEach
    fun setUpStore() {
        tableName = DynamoDbLocalFixture.newTableName()
        client = DynamoDbLocalFixture.clientForTest()
        properties = JournalIdempotencyDynamoDbProperties(tableName = tableName, region = "us-east-1")
        createAdapter = DynamoDbJournalCreateUnitAdapter(client, properties, ids, Clock.systemUTC())
        readStore = DynamoDbJournalReadStore(
            client,
            properties,
            MockEnvironment()
                .withProperty("finance.journal.idempotency.store", "dynamodb")
                .withProperty("finance.journal.create-unit.dynamodb.enabled", "true"),
            maxUnprocessedRetries = 3,
        )
        owners.clear()
    }

    override fun seedInvestment(owner: String, id: UUID, occurredAt: Instant, assetName: String) {
        create(owner, id, occurredAt, investment(assetName, occurredAt))
    }

    override fun seedStudy(owner: String, id: UUID, occurredAt: Instant, title: String, questions: List<String>) {
        create(owner, id, occurredAt, study(title, questions, occurredAt))
    }

    override fun softDelete(id: UUID) {
        val owner = requireNotNull(owners[id]) { "softDelete on an unseeded id" }
        client.updateItem(
            UpdateItemRequest.builder()
                .tableName(tableName)
                .key(DynamoDbJournalCreateUnitAdapter.journalKey(IdentityUserId(owner), id))
                .updateExpression("SET deletedAt = :d")
                .expressionAttributeValues(mapOf(":d" to AttributeValue.builder().s("2026-08-12T06:00:00.000000Z").build()))
                .build(),
        )
    }

    private fun create(owner: String, id: UUID, occurredAt: Instant, command: JournalCreateCommand) {
        nextId = id
        owners[id] = owner
        val result = createAdapter.create(
            JournalCreateUnitRequest(
                owner = IdentityUserId(owner),
                idempotencyKey = "seed-$id",
                requestFingerprint = "v1:sha256:" + "f".repeat(64),
                command = command,
            ),
        )
        check(result is labs.ranikun.finance.journal.application.JournalCreateUnitResult.Created) { "seed failed" }
    }

    private fun time(occurredAt: Instant) = ResolvedJournalTime(
        occurredAt = occurredAt,
        occurredLocalAt = LocalDateTime.ofInstant(occurredAt, ZoneId.of("Asia/Seoul")),
        occurredTimeZone = "Asia/Seoul",
    )

    private fun investment(assetName: String, occurredAt: Instant): JournalCreateCommand = JournalCreateCommand.Investment(
        assetName = assetName,
        action = JournalAction.BUY,
        reasoning = "근거",
        emotion = null,
        occurredAt = time(occurredAt),
    )

    private fun study(title: String, questions: List<String>, occurredAt: Instant): JournalCreateCommand = JournalCreateCommand.Study(
        title = title,
        keyContent = "핵심",
        openQuestions = questions,
        occurredAt = time(occurredAt),
    )
}
