package labs.ranikun.finance.journal.persistence

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalCursor
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import org.springframework.dao.TransientDataAccessResourceException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes
import software.amazon.awssdk.services.dynamodb.model.QueryRequest
import software.amazon.awssdk.services.dynamodb.model.QueryResponse
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Docker 없이 조회 어댑터의 페이지 채우기, 삭제 제외, 본문 읽기 크기, 커서 왕복, UnprocessedKeys 재시도·소진, 원시 형식을 확인한다(클라이언트는 모의 객체).
 */
class DynamoDbJournalReadStoreUnitTests {

    private val owner = IdentityUserId("read-user")
    private val table = "read-table"
    private val idA = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e1")
    private val idB = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e2")
    private val idC = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e3")

    private val client: DynamoDbClient = Mockito.mock(DynamoDbClient::class.java)
    private val registry = SimpleMeterRegistry()
    private val store = DynamoDbJournalReadStore(
        client,
        JournalIdempotencyDynamoDbProperties(tableName = table, region = "us-east-1"),
        maxUnprocessedRetries = 2,
        metrics = DynamoDbJournalMetrics(registry),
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
        assertThat(unreadLists()).isEqualTo(1.0)
        assertThat(registry.throttleCounts("journal_list")).containsExactly(2.0, 0.0, 1.0)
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
        assertThat(unreadLists()).isZero()
        assertThat(registry.throttleCounts("journal_list")).containsExactly(1.0, 1.0, 0.0)
    }

    private fun unreadLists() = registry.get("ranikun.dynamodb.batch.exhausted").tag("operation", "journal_list").counter().count()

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
    fun onlyTheRequestedNumberOfBodiesIsReadWhenNothingIsMissing() {
        val live = (0 until 100).map { UUID.fromString("0190e8f0-8a00-7000-8000-%012d".format(3000 + it)) }
        val counters = fakeTable(live.map { Pair(it, "investment") }, deletedIds = emptySet())

        val rows = store.findList(owner, cursor = null, limitPlusOne = 1, type = null)

        assertThat(rows.map { it.journalId }).containsExactly(live[0])
        // 색인 Query는 100개를 읽되 빠진 본문이 없으면 본문은 필요한 1개만 읽는다.
        assertThat(counters.queryCalls.get()).isEqualTo(1)
        assertThat(counters.batchCalls.get()).isEqualTo(1)
        assertThat(counters.batchKeys.get()).isEqualTo(1)
    }

    @Test
    fun manyDeletedItemsDoNotMultiplyQueryAndBatchRoundTrips() {
        val deleted = (0 until 300).map { UUID.fromString("0190e8f0-8a00-7000-8000-%012d".format(1000 + it)) }
        val live = listOf(UUID.fromString("0190e8f0-8a00-7000-8000-000000009001"), UUID.fromString("0190e8f0-8a00-7000-8000-000000009002"))
        val counters = fakeTable(deleted.map { Pair(it, "investment") } + live.map { Pair(it, "investment") }, deletedIds = deleted.toSet())

        val rows = store.findList(owner, cursor = null, limitPlusOne = 2, type = null)

        assertThat(rows.map { it.journalId }).containsExactly(live[0], live[1])
        // 색인 Query는 100개씩 4회다. 본문은 삭제 300건과 살아 있는 2건을 모두 읽으므로 키 302개를 읽는다.
        // 첫 왕복만 필요한 2개를 읽고, 삭제된 본문을 만난 뒤에는 하한 25 단위로 13회 읽는다.
        // 이전 구현은 Query가 limit=2 기준으로 150회였고, 이 구현도 삭제 건수에 비례해 늘지 않는다.
        assertThat(counters.queryCalls.get()).isEqualTo(4)
        assertThat(counters.batchCalls.get()).isEqualTo(14)
        assertThat(counters.batchKeys.get()).isEqualTo(302)
    }

    /** 색인을 읽은 뒤 본문을 읽기 전에 지워지거나 사라진 저널이 있어도 쪽을 끝까지 넘기면 남은 저널이 한 번씩만 나온다. */
    @Test
    fun bodiesMissingBetweenIndexAndBodyReadsAreFilledWithoutGapsOrDuplicates() {
        val ids = (0 until 130).map { UUID.fromString("0190e8f0-8a00-7000-8000-%012d".format(7000 + it)) }
        val deleted = setOf(ids[1], ids[40], ids[99], ids[100])
        val absent = setOf(ids[0], ids[2], ids[41], ids[129])
        fakeTable(ids.map { Pair(it, "investment") }, deletedIds = deleted, absentIds = absent)

        val seen = ArrayList<UUID>()
        var cursor: JournalCursor? = null
        do {
            val rows = store.findList(owner, cursor, limitPlusOne = 8, type = null)
            val page = rows.take(7)
            page.mapTo(seen) { it.journalId }
            cursor = page.lastOrNull()?.let { JournalCursor(version = 1, type = null, occurredAtUtc = it.occurredAtUtc, journalId = it.journalId) }
        } while (rows.size == 8)

        assertThat(seen).containsExactlyElementsOf(ids - deleted - absent)
    }

    @Test
    fun manyOtherTypeItemsDoNotMultiplyQueryRoundTrips() {
        val others = (0 until 300).map { UUID.fromString("0190e8f0-8a00-7000-8000-%012d".format(2000 + it)) }
        val study = UUID.fromString("0190e8f0-8a00-7000-8000-000000009100")
        val counters = fakeTable(others.map { Pair(it, "investment") } + Pair(study, "study"), deletedIds = emptySet())

        val rows = store.findList(owner, cursor = null, limitPlusOne = 1, type = "study")

        assertThat(rows.map { it.journalId }).containsExactly(study)
        assertThat(counters.queryCalls.get()).isEqualTo(4)
    }

    @Test
    fun walkingPagesHasNoGapOrDuplicateAcrossBatchChunksWithDeletedAndTypeMix() {
        val base = Instant.parse("2026-08-12T05:30:00Z")
        // 250건: 7건 중 3건은 삭제, 5건 중 1건은 study, 시각은 3건씩 같다. 목록 순서는 시각 내림차순 후 id 내림차순이다.
        val entries = (0 until 250).map {
            Pair(UUID.fromString("0190e8f0-8a00-7000-8000-%012d".format(900_000 - it)), if (it % 5 == 0) "study" else "investment")
        }
        val deleted = entries.filterIndexed { index, _ -> index % 7 == 3 }.map { it.first }.toSet()
        fakeTable(entries, deletedIds = deleted) { index -> base.minusSeconds((index / 3).toLong()) }
        val live = entries.filter { it.first !in deleted }.map { it.first }
        val liveStudy = entries.filter { it.first !in deleted && it.second == "study" }.map { it.first }

        assertThat(walk(limitPlusOne = 3, type = null)).containsExactlyElementsOf(live)
        assertThat(walk(limitPlusOne = 1, type = null)).containsExactlyElementsOf(live)
        assertThat(walk(limitPlusOne = 40, type = null)).containsExactlyElementsOf(live)
        assertThat(walk(limitPlusOne = 2, type = "study")).containsExactlyElementsOf(liveStudy)
    }

    @Test
    fun fakeIndexKeyMatchesWriterKeyFormatForCursorRoundTrip() {
        val at = Instant.parse("2026-08-12T05:30:00.123456Z")
        fakeTable(listOf(Pair(idA, "investment")), deletedIds = emptySet()) { at }

        val row = store.findList(owner, cursor = null, limitPlusOne = 1, type = null).single()

        assertThat(row.occurredAtUtc).isEqualTo(at)
        assertThat(DynamoDbJournalReadStore.listSortKey(at, idA)).isEqualTo("OCC#" + JournalTimeKey.ofInstant(at) + "#" + idA)
    }

    /** 커서로 끝까지 넘겨 모든 목록을 모은다. 페이지가 limitPlusOne보다 적으면 끝이다. */
    private fun walk(limitPlusOne: Int, type: String?): List<UUID> {
        val walked = mutableListOf<UUID>()
        var cursor: JournalCursor? = null
        var pages = 0
        while (true) {
            check(++pages <= 1_000) { "pagination did not terminate" }
            val page = store.findList(owner, cursor, limitPlusOne, type)
            walked += page.map { it.journalId }
            if (page.size < limitPlusOne) break
            val last = page.last()
            cursor = JournalCursor(1, last.occurredAtUtc, last.journalId, type)
        }
        return walked
    }

    /** 호출 횟수와 본문 키 수를 센다. */
    private class FakeCounters {
        val queryCalls = AtomicInteger()
        val batchCalls = AtomicInteger()
        val batchKeys = AtomicInteger()
    }

    /**
     * 목록 색인을 흉내 낸다. 항목은 목록 순서(시각·id 내림차순, 실제 색인 키 형식)로 놓이고, Query는 `:high` 상한과
     * exclusiveStartKey로 자르며 limit은 필터 전 개수다. LastEvaluatedKey는 남은 항목이 있을 때만 준다.
     */
    private fun fakeTable(
        entries: List<Pair<UUID, String>>,
        deletedIds: Set<UUID>,
        absentIds: Set<UUID> = emptySet(),
        occurredAt: (Int) -> Instant = { index -> Instant.ofEpochSecond(100_000L - index) },
    ): FakeCounters {
        val counters = FakeCounters()
        val times = entries.indices.map(occurredAt)
        val list = entries.mapIndexed { index, (id, type) ->
            mapOf(
                "pk" to s("USER#read-user"),
                "sk" to s(DynamoDbJournalReadStore.listSortKey(times[index], id)),
                "journalId" to s(id.toString()),
                "type" to s(type),
            )
        }
        val bodies = entries.mapIndexed { index, (id, type) ->
            id to body(id, deleted = id in deletedIds).toMutableMap().also {
                it["type"] = s(type)
                it["occurredAt"] = s(JournalTimeKey.ofInstant(times[index]))
                it["occurredLocalAt"] = s(JournalTimeKey.ofLocal(LocalDateTime.ofInstant(times[index], ZoneOffset.UTC)))
            }
        }.toMap()
        Mockito.`when`(client.query(any(QueryRequest::class.java))).thenAnswer { invocation ->
            counters.queryCalls.incrementAndGet()
            val request = invocation.getArgument<QueryRequest>(0)
            val high = request.expressionAttributeValues()[":high"]?.s()
            val scoped = if (high == null) list else list.filter { it["sk"]!!.s() <= high }
            val startSk = request.exclusiveStartKey()?.get("sk")?.s()
            val from = if (startSk == null) 0 else scoped.indexOfFirst { it["sk"]!!.s() == startSk } + 1
            val end = minOf(scoped.size, from + request.limit())
            val raw = scoped.subList(from, end)
            val typeFilter = request.expressionAttributeValues()[":type"]?.s()
            val matched = raw.filter { typeFilter == null || it["type"]!!.s() == typeFilter }
            val lastKey = if (end < scoped.size) raw.last().filterKeys { it == "pk" || it == "sk" } else emptyMap()
            QueryResponse.builder().items(matched).lastEvaluatedKey(lastKey).build()
        }
        Mockito.`when`(client.batchGetItem(any(BatchGetItemRequest::class.java))).thenAnswer { invocation ->
            counters.batchCalls.incrementAndGet()
            val keys = invocation.getArgument<BatchGetItemRequest>(0).requestItems()[table]!!.keys()
            counters.batchKeys.addAndGet(keys.size)
            val items = keys.map { key -> UUID.fromString(key["sk"]!!.s().removePrefix("JOURNAL#")) }
                .filter { it !in absentIds }.map(bodies::getValue)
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
