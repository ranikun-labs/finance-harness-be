package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import org.springframework.dao.TransientDataAccessResourceException
import org.springframework.mock.env.MockEnvironment
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes
import software.amazon.awssdk.services.dynamodb.model.QueryRequest
import software.amazon.awssdk.services.dynamodb.model.QueryResponse
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Docker 없이 조회 어댑터의 페이지 채우기, 삭제 제외, UnprocessedKeys 재시도·소진, 원시 형식을 확인한다(클라이언트는 모의 객체).
 */
class DynamoDbJournalReadStoreUnitTests {

    private val owner = IdentityUserId("read-user")
    private val table = "read-table"
    private val idA = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e1")
    private val idB = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e2")
    private val idC = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e3")

    private val client: DynamoDbClient = Mockito.mock(DynamoDbClient::class.java)
    private val environment = MockEnvironment()
        .withProperty("finance.journal.idempotency.store", "dynamodb")
        .withProperty("finance.journal.create-unit.dynamodb.enabled", "true")
    private val store = DynamoDbJournalReadStore(
        client,
        JournalIdempotencyDynamoDbProperties(tableName = table, region = "us-east-1"),
        environment,
        maxUnprocessedRetries = 2,
    )

    @Test
    fun pageFillSkipsDeletedBodiesAndReadsNextQueryPage() {
        // 첫 페이지: A(삭제), B. 다음 페이지가 있으므로 C를 더 읽어 limitPlusOne=2를 채운다.
        Mockito.`when`(client.query(any(QueryRequest::class.java))).thenReturn(
            queryResponse(listOf(idA, idB), lastKey = mapOf("pk" to s("x"))),
            queryResponse(listOf(idC), lastKey = null),
        )
        Mockito.`when`(client.batchGetItem(any(BatchGetItemRequest::class.java))).thenAnswer { invocation ->
            val request = invocation.getArgument<BatchGetItemRequest>(0)
            val keys = request.requestItems()[table]!!.keys()
            val items = keys.map { key ->
                val id = key["sk"]!!.s().removePrefix("JOURNAL#")
                body(UUID.fromString(id), deleted = id == idA.toString())
            }
            BatchGetItemResponse.builder().responses(mapOf(table to items)).build()
        }

        val rows = store.findList(owner, cursor = null, limitPlusOne = 2, type = null)

        assertThat(rows.map { it.journalId }).containsExactly(idB, idC)
        assertThat(rows.first().occurredAtUtc.toString()).isEqualTo("2026-08-12T05:30:00Z")
    }

    @Test
    fun unprocessedKeysAreRetriedThenFailWhenExhausted() {
        Mockito.`when`(client.query(any(QueryRequest::class.java))).thenReturn(queryResponse(listOf(idA), lastKey = null))
        Mockito.`when`(client.batchGetItem(any(BatchGetItemRequest::class.java)))
            .thenReturn(unprocessed())

        assertThatThrownBy { store.findList(owner, cursor = null, limitPlusOne = 1, type = null) }
            .isInstanceOf(TransientDataAccessResourceException::class.java)
        // 최초 1회 + 재시도 2회 = 3회
        Mockito.verify(client, Mockito.times(3)).batchGetItem(any(BatchGetItemRequest::class.java))
    }

    @Test
    fun unprocessedKeysAreRetriedUntilTheBatchCompletes() {
        Mockito.`when`(client.query(any(QueryRequest::class.java))).thenReturn(queryResponse(listOf(idA), lastKey = null))
        Mockito.`when`(client.batchGetItem(any(BatchGetItemRequest::class.java))).thenReturn(
            unprocessed(),
            BatchGetItemResponse.builder().responses(mapOf(table to listOf(body(idA, deleted = false)))).build(),
        )

        val rows = store.findList(owner, cursor = null, limitPlusOne = 1, type = null)

        assertThat(rows.map { it.journalId }).containsExactly(idA)
    }

    @Test
    fun storedFormatIsParsedFromFixedWidthValues() {
        Mockito.`when`(client.query(any(QueryRequest::class.java))).thenReturn(queryResponse(listOf(idA), lastKey = null))
        Mockito.`when`(client.batchGetItem(any(BatchGetItemRequest::class.java))).thenReturn(
            BatchGetItemResponse.builder().responses(mapOf(table to listOf(body(idA, deleted = false)))).build(),
        )

        val row = store.findList(owner, cursor = null, limitPlusOne = 1, type = null).single()

        assertThat(row.type).isEqualTo("investment")
        assertThat(row.occurredLocalAt.toString()).isEqualTo("2026-08-12T14:30")
        assertThat(row.timeZone).isEqualTo("Asia/Seoul")
    }

    @Test
    fun manyDeletedItemsDoNotMultiplyQueryAndBatchRoundTrips() {
        val deleted = (0 until 300).map { UUID.fromString("0190e8f0-8a00-7000-8000-%012d".format(1000 + it)) }
        val live = listOf(UUID.fromString("0190e8f0-8a00-7000-8000-000000009001"), UUID.fromString("0190e8f0-8a00-7000-8000-000000009002"))
        val queries = fakeTable(deleted.map { Pair(it, "investment") } + live.map { Pair(it, "investment") }, deletedIds = deleted.toSet())

        val rows = store.findList(owner, cursor = null, limitPlusOne = 2, type = null)

        assertThat(rows.map { it.journalId }).containsExactly(live[0], live[1])
        // 300건을 건너뛰어도 Query는 최소 크기 100으로 4회 안에 끝난다. 이전 구현은 limit=2라 150회였다.
        assertThat(queries.queryCalls.get()).isLessThanOrEqualTo(4)
        assertThat(queries.batchCalls.get()).isLessThanOrEqualTo(4)
    }

    @Test
    fun manyOtherTypeItemsDoNotMultiplyQueryRoundTrips() {
        val others = (0 until 300).map { UUID.fromString("0190e8f0-8a00-7000-8000-%012d".format(2000 + it)) }
        val study = UUID.fromString("0190e8f0-8a00-7000-8000-000000009100")
        val queries = fakeTable(others.map { Pair(it, "investment") } + Pair(study, "study"), deletedIds = emptySet())

        val rows = store.findList(owner, cursor = null, limitPlusOne = 1, type = "study")

        assertThat(rows.map { it.journalId }).containsExactly(study)
        assertThat(queries.queryCalls.get()).isLessThanOrEqualTo(4)
    }

    /** 목록 항목을 역순 Query처럼 흉내 낸다. limit은 필터 전 개수이고 LastEvaluatedKey는 남은 항목이 있을 때만 준다. */
    private class FakeCounters {
        val queryCalls = AtomicInteger()
        val batchCalls = AtomicInteger()
    }

    private fun fakeTable(entries: List<Pair<UUID, String>>, deletedIds: Set<UUID>): FakeCounters {
        val counters = FakeCounters()
        val list = entries.mapIndexed { index, (id, type) ->
            mapOf(
                "pk" to s("USER#read-user"),
                "sk" to s("OCC#%05d#%s".format(100_000 - index, id)),
                "journalId" to s(id.toString()),
                "type" to s(type),
            )
        }
        val bodies = entries.associate { (id, type) ->
            id to body(id, deleted = id in deletedIds).toMutableMap().also { it["type"] = s(type) }
        }
        Mockito.`when`(client.query(any(QueryRequest::class.java))).thenAnswer { invocation ->
            counters.queryCalls.incrementAndGet()
            val request = invocation.getArgument<QueryRequest>(0)
            val startSk = request.exclusiveStartKey()?.get("sk")?.s()
            val from = if (startSk == null) 0 else list.indexOfFirst { it["sk"]!!.s() == startSk } + 1
            val end = minOf(list.size, from + request.limit())
            val raw = list.subList(from, end)
            val typeFilter = request.expressionAttributeValues()[":type"]?.s()
            val matched = raw.filter { typeFilter == null || it["type"]!!.s() == typeFilter }
            val lastKey = if (end < list.size) raw.last().filterKeys { it == "pk" || it == "sk" } else emptyMap()
            QueryResponse.builder().items(matched).lastEvaluatedKey(lastKey).build()
        }
        Mockito.`when`(client.batchGetItem(any(BatchGetItemRequest::class.java))).thenAnswer { invocation ->
            counters.batchCalls.incrementAndGet()
            val keys = invocation.getArgument<BatchGetItemRequest>(0).requestItems()[table]!!.keys()
            val items = keys.map { key -> bodies.getValue(UUID.fromString(key["sk"]!!.s().removePrefix("JOURNAL#"))) }
            BatchGetItemResponse.builder().responses(mapOf(table to items)).build()
        }
        return counters
    }

    private fun queryResponse(ids: List<UUID>, lastKey: Map<String, AttributeValue>?): QueryResponse {
        val builder = QueryResponse.builder().items(
            ids.map { id ->
                mapOf(
                    "pk" to s("USER#read-user"),
                    "sk" to s("OCC#10001786512600000000#$id"),
                    "journalId" to s(id.toString()),
                    "type" to s("investment"),
                )
            },
        )
        if (lastKey != null) builder.lastEvaluatedKey(lastKey)
        return builder.build()
    }

    private fun unprocessed(): BatchGetItemResponse = BatchGetItemResponse.builder()
        .responses(mapOf(table to emptyList()))
        .unprocessedKeys(
            mapOf(
                table to KeysAndAttributes.builder().keys(
                    listOf(mapOf("pk" to s("USER#read-user"), "sk" to s("JOURNAL#$idA"))),
                ).build(),
            ),
        )
        .build()

    private fun body(id: UUID, deleted: Boolean): Map<String, AttributeValue> {
        val item = mutableMapOf(
            "pk" to s("USER#read-user"),
            "sk" to s("JOURNAL#$id"),
            "journalId" to s(id.toString()),
            "type" to s("investment"),
            "occurredAt" to s("10001786512600000000"),
            "occurredLocalAt" to s("10001786545000000000"),
            "occurredTimeZone" to s("Asia/Seoul"),
            "createdAt" to s("2026-08-12T05:30:00.000000Z"),
            "updatedAt" to s("2026-08-12T05:30:00.000000Z"),
            "revision" to AttributeValue.builder().n("0").build(),
            "assetName" to s("ETF"),
            "action" to s("buy"),
            "reasoning" to s("r"),
        )
        if (deleted) item["deletedAt"] = s("2026-08-12T05:40:00.000000Z")
        return item
    }

    private fun s(value: String): AttributeValue = AttributeValue.builder().s(value).build()
}
