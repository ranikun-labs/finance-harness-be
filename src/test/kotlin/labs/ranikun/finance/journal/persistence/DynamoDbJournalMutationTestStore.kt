package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalCreateCommand
import labs.ranikun.finance.journal.application.JournalCreateUnitRequest
import labs.ranikun.finance.journal.application.JournalCreateUnitResult
import labs.ranikun.finance.journal.application.JournalEditContent
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.application.ResolvedJournalTime
import labs.ranikun.finance.journal.domain.JournalAction
import labs.ranikun.finance.journal.domain.JournalEmotion
import org.assertj.core.api.Assertions.assertThat
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import software.amazon.awssdk.services.dynamodb.model.QueryRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** 시험이 정한 시각을 돌려주는 시계. 정하지 않으면 실제 시각이다. */
internal class SettableClock(var fixed: Instant? = null) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = fixed ?: Instant.now()
}

/** DynamoDB Local의 새 테이블 하나와 그 테이블을 쓰는 실제 어댑터 묶음. 저장된 항목을 직접 읽고 준비하는 도구를 함께 둔다. */
internal class DynamoDbJournalMutationTestStore {

    private val tableName = DynamoDbLocalFixture.newTableName()
    private val properties = JournalIdempotencyDynamoDbProperties(tableName = tableName, region = "us-east-1")
    private var nextId: UUID = UUID.randomUUID()

    /** 실패 주입용 spy. 호출은 실제 DynamoDB Local로 간다. */
    val client: DynamoDbClient = Mockito.spy(DynamoDbLocalFixture.clientForTest())
    val clock = SettableClock()
    val mutations = DynamoDbJournalMutationUnitAdapter(client, properties, clock)
    val retrospectives = DynamoDbJournalRetrospectiveAdapter(client, properties, clock)
    val deletedList = DynamoDbJournalDeletedListAdapter(client, properties)

    private val creates = DynamoDbJournalCreateUnitAdapter(
        client,
        properties,
        object : JournalIdGenerator {
            override fun generate(): UUID = nextId
        },
        Clock.systemUTC(),
    )

    /** 실제 생성 경로로 만든 뒤 리비전만 맞춘다. */
    fun seedActive(owner: IdentityUserId, journalId: UUID, content: JournalEditContent, revision: Long) {
        nextId = journalId
        val time = ResolvedJournalTime(
            occurredAt = Instant.parse("2026-08-12T05:30:00Z"),
            occurredLocalAt = LocalDateTime.of(2026, 8, 12, 14, 30),
            occurredTimeZone = "Asia/Seoul",
        )
        val command = when (content) {
            is JournalEditContent.Investment ->
                JournalCreateCommand.Investment(content.assetName, content.action, content.reasoning, content.emotion, time)

            is JournalEditContent.Study -> JournalCreateCommand.Study(content.title, content.keyContent, content.openQuestions, time)
        }
        val created = creates.create(JournalCreateUnitRequest(owner, "seed-$journalId", "v1:sha256:" + "f".repeat(64), command))
        check(created is JournalCreateUnitResult.Created) { "seed failed" }
        if (revision != 0L) {
            updateBody(owner, journalId, "SET revision = :v", AttributeValue.builder().n(revision.toString()).build())
        }
    }

    /** 활성 목록 항목은 두고 본문에만 삭제 표시를 넣는다(변경 어댑터가 생기기 전 형식). */
    fun markBodyDeletedOnly(owner: IdentityUserId, journalId: UUID) {
        updateBody(
            owner, journalId, "SET deletedAt = :v, revision = revision + :one",
            AttributeValue.builder().s("2026-08-12T05:40:00Z").build(),
            mapOf(":one" to AttributeValue.builder().n("1").build()),
        )
    }

    /** 저널 본문의 리비전과 삭제 표시만 직접 바꾼다. 목록 항목은 그대로다. */
    fun changeBody(owner: IdentityUserId, journalId: UUID, revision: Long, deleted: Boolean) {
        val deletedAt = mapOf(":d" to AttributeValue.builder().s("2026-08-12T05:40:00.000000Z").build())
        updateBody(
            owner, journalId, if (deleted) "SET revision = :v, deletedAt = :d" else "SET revision = :v REMOVE deletedAt",
            AttributeValue.builder().n(revision.toString()).build(),
            if (deleted) deletedAt else emptyMap(),
        )
    }

    fun putRaw(item: Map<String, AttributeValue>) {
        DynamoDbLocalFixture.clientForTest().putItem(PutItemRequest.builder().tableName(tableName).item(item).build())
    }

    /**
     * 다음 트랜잭션 쓰기가 전송되기 직전에 [competitor]를 끝까지 실행한다. 판정용 읽기는 이미 끝난 뒤이므로
     * 경쟁 변경이 읽기와 쓰기 사이에 커밋된 상황이 매번 똑같이 만들어진다.
     */
    fun beforeNextWrite(competitor: () -> Unit) {
        val real = DynamoDbLocalFixture.clientForTest()
        val pending = AtomicBoolean(true)
        Mockito.doAnswer { call ->
            if (pending.compareAndSet(true, false)) competitor()
            real.transactWriteItems(call.getArgument<TransactWriteItemsRequest>(0))
        }.`when`(client).transactWriteItems(any(TransactWriteItemsRequest::class.java))
    }

    fun body(owner: IdentityUserId, journalId: UUID): Map<String, AttributeValue> {
        val key = DynamoDbJournalCreateUnitAdapter.journalKey(owner, journalId)
        return DynamoDbLocalFixture.rawItem(tableName, key.getValue("pk").s(), key.getValue("sk").s())
    }

    fun stored(owner: IdentityUserId, journalId: UUID): StoredJournal {
        val item = body(owner, journalId)
        fun str(name: String) = item.getValue(name).s()
        val content = if (str("type") == "investment") {
            JournalEditContent.Investment(
                str("assetName"), JournalAction.fromWire(str("action")), str("reasoning"), item["emotion"]?.let { JournalEmotion.fromWire(it.s()) },
            )
        } else {
            JournalEditContent.Study(str("title"), str("keyContent"), item.getValue("openQuestions").l().map { it.s() })
        }
        return StoredJournal(item.getValue("revision").n().toLong(), item.containsKey("deletedAt"), content)
    }

    /**
     * 본문과 목록 항목이 어긋나지 않았는지 파티션 전체로 확인한다.
     * 활성 본문은 `OCC#` 하나만, 삭제된 본문은 `DEL#` 하나만 있어야 하고 키·유형·리비전이 본문과 같아야 한다.
     */
    fun assertListItemsMatchBodies(owner: IdentityUserId) {
        val items = partition(owner)
        fun sk(item: Map<String, AttributeValue>) = item.getValue("sk").s()
        val expected = items.filter { sk(it).startsWith("JOURNAL#") }.associate { body ->
            val id = body.getValue("journalId").s()
            val type = body.getValue("type").s()
            val deletedAt = body["deletedAt"]?.s()
            if (deletedAt == null) {
                "OCC#" + body.getValue("occurredAt").s() + "#" + id to listOf(id, type)
            } else {
                "DEL#" + JournalTimeKey.ofInstant(Instant.parse(deletedAt)) + "#" + id to
                    listOf(id, type, body.getValue("revision").n(), deletedAt)
            }
        }
        val actual = items.filter { sk(it).startsWith("OCC#") || sk(it).startsWith("DEL#") }.associate { item ->
            sk(item) to listOfNotNull(
                item.getValue("journalId").s(), item.getValue("type").s(), item["revision"]?.n(), item["deletedAt"]?.s(),
            )
        }
        assertThat(actual).isEqualTo(expected)
    }

    /** 소유자 파티션의 모든 항목. */
    fun partition(owner: IdentityUserId): List<Map<String, AttributeValue>> {
        val pk = DynamoDbJournalIdempotencyRepositoryAdapter.partitionKey(owner.value)
        return DynamoDbLocalFixture.clientForTest().queryPaginator(
            QueryRequest.builder().tableName(tableName).consistentRead(true).keyConditionExpression("pk = :pk")
                .expressionAttributeValues(mapOf(":pk" to AttributeValue.builder().s(pk).build())).build(),
        ).items().toList()
    }

    private fun updateBody(
        owner: IdentityUserId,
        journalId: UUID,
        expression: String,
        value: AttributeValue,
        more: Map<String, AttributeValue> = emptyMap(),
    ) {
        DynamoDbLocalFixture.clientForTest().updateItem(
            UpdateItemRequest.builder()
                .tableName(tableName)
                .key(DynamoDbJournalCreateUnitAdapter.journalKey(owner, journalId))
                .updateExpression(expression)
                .expressionAttributeValues(mapOf(":v" to value) + more)
                .build(),
        )
    }
}
