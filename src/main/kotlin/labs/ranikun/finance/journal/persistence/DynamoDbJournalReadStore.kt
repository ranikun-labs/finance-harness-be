package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalCursor
import labs.ranikun.finance.journal.application.JournalDetailRecord
import labs.ranikun.finance.journal.application.JournalListRecord
import labs.ranikun.finance.journal.application.JournalReadStore
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Primary
import org.springframework.core.env.Environment
import org.springframework.dao.DataAccessException
import org.springframework.dao.TransientDataAccessResourceException
import org.springframework.stereotype.Component
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes
import software.amazon.awssdk.services.dynamodb.model.QueryRequest
import java.time.Instant
import java.util.UUID

const val JOURNAL_READ_STORE_DYNAMODB_PREFIX = "finance.journal.read-store.dynamodb"
const val JOURNAL_READ_STORE_DYNAMODB_ENABLED = "enabled"

/**
 * [JournalReadStore]의 DynamoDB 구현. 기본은 꺼짐이다(`finance.journal.read-store.dynamodb.enabled=true`).
 *
 * 읽기 경로:
 * - 상세·열린 질문: 소유자 파티션 안의 본문 키로 ConsistentRead GetItem. 삭제 표시가 있으면 없는 것으로 본다.
 * - 목록: 같은 파티션의 `OCC#` 목록 항목을 ConsistentRead Query(역순)로 읽고, 본문을 BatchGetItem(ConsistentRead)으로 가져와
 *   목록 순서대로 다시 맞춘다. 본문이 없거나 삭제 표시가 있으면 뺀다. 빠진 만큼 다음 Query 페이지를 읽는다.
 *   LastEvaluatedKey가 없을 때만 끝이다. 본문이 정본이고 목록 항목은 순서를 위한 색인이다.
 * - UnprocessedKeys는 유한 횟수만 재시도하고, 그래도 남으면 실패한다. 부분 결과를 정상처럼 돌려주지 않는다.
 * - Scan은 쓰지 않는다. 사용자 파티션 밖을 읽지 않는다.
 *
 * 시작 시 거부: 이 조회를 켜려면 생성 단위 DynamoDB 구현과 `finance.journal.idempotency.store=dynamodb`가 같이 켜져 있어야 한다.
 * 조회만 켜고 생성이 PostgreSQL이면 방금 만든 저널이 목록에 없으므로 기동을 실패시킨다.
 */
@Component
@Primary
@ConditionalOnProperty(prefix = JOURNAL_READ_STORE_DYNAMODB_PREFIX, name = [JOURNAL_READ_STORE_DYNAMODB_ENABLED], havingValue = "true")
class DynamoDbJournalReadStore(
    private val client: DynamoDbClient,
    private val properties: JournalIdempotencyDynamoDbProperties,
    environment: Environment,
    @Value("\${finance.journal.read-store.dynamodb.max-unprocessed-retries:3}") private val maxUnprocessedRetries: Int,
) : JournalReadStore {

    init {
        check(environment.getProperty(JOURNAL_IDEMPOTENCY_STORE_FULL_KEY) == "dynamodb") {
            "finance.journal.read-store.dynamodb.enabled=true 는 finance.journal.idempotency.store=dynamodb 와 함께 켜야 한다."
        }
        check(environment.getProperty(JOURNAL_CREATE_UNIT_DYNAMODB_FULL_KEY) == "true") {
            "finance.journal.read-store.dynamodb.enabled=true 는 finance.journal.create-unit.dynamodb.enabled=true 와 함께 켜야 한다. " +
                "생성이 PostgreSQL이면 방금 만든 저널이 목록에 보이지 않는다."
        }
    }

    override fun findDetail(owner: IdentityUserId, journalId: UUID): JournalDetailRecord? {
        val item = liveBody(owner, journalId) ?: return null
        return JournalDetailRecord(
            journalId = UUID.fromString(str(item, ATTR_JOURNAL_ID)),
            type = str(item, ATTR_TYPE),
            occurredLocalAt = JournalTimeKey.local(str(item, ATTR_OCCURRED_LOCAL_AT)),
            timeZone = str(item, ATTR_OCCURRED_TIME_ZONE),
            createdAt = Instant.parse(str(item, ATTR_CREATED_AT)),
            updatedAt = Instant.parse(str(item, ATTR_UPDATED_AT)),
            assetName = optStr(item, ATTR_ASSET_NAME),
            action = optStr(item, ATTR_ACTION),
            reasoning = optStr(item, ATTR_REASONING),
            emotion = optStr(item, ATTR_EMOTION),
            title = optStr(item, ATTR_TITLE),
            keyContent = optStr(item, ATTR_KEY_CONTENT),
            revision = item[ATTR_REVISION]?.n()?.toLong() ?: 0L,
            openQuestions = openQuestions(item),
        )
    }

    override fun findStudyOpenQuestions(owner: IdentityUserId, journalId: UUID): List<String> {
        val item = liveBody(owner, journalId) ?: return emptyList()
        return openQuestions(item)
    }

    override fun findList(
        owner: IdentityUserId,
        cursor: JournalCursor?,
        limitPlusOne: Int,
        type: String?,
    ): List<JournalListRecord> {
        val result = ArrayList<JournalListRecord>()
        val cursorSortKey = cursor?.let { listSortKey(it.occurredAtUtc, it.journalId) }
        var startKey: Map<String, AttributeValue>? = null
        while (result.size < limitPlusOne) {
            val remaining = limitPlusOne - result.size
            // 색인 Query는 삭제·다른 종류 항목이 많아도 왕복이 폭증하지 않도록 최소 100개씩 읽는다.
            val page = try {
                client.query(listQuery(owner, cursorSortKey, type, maxOf(remaining, INDEX_QUERY_LIMIT), startKey))
            } catch (exception: SdkException) {
                throw readFailure("list", exception)
            }

            val candidates = page.items().filter { it[ATTR_SK_NAME]?.s() != cursorSortKey }
                .filter { type == null || it[ATTR_TYPE]?.s() == type }
                .map { UUID.fromString(str(it, ATTR_JOURNAL_ID)) }
            // 본문은 남은 필요 수만큼만 읽고(하한 MIN_BODY_BATCH) 채워지면 멈춘다. 멈춘 뒤 남은 후보는 읽지 않으며,
            // 다음 호출은 마지막으로 돌려준 항목의 커서 뒤부터 다시 색인을 읽으므로 누락·중복이 없다.
            var position = 0
            while (position < candidates.size && result.size < limitPlusOne) {
                val need = limitPlusOne - result.size
                val chunk = candidates.subList(position, minOf(candidates.size, position + need.coerceIn(MIN_BODY_BATCH, BATCH_LIMIT)))
                position += chunk.size
                val bodies = batchGetBodies(owner, chunk)
                for (id in chunk) {
                    val body = bodies[id] ?: continue
                    if (body.containsKey(ATTR_DELETED_AT)) continue
                    result.add(toListRecord(body))
                }
            }

            val next = page.lastEvaluatedKey()
            if (next.isNullOrEmpty()) break
            startKey = next
        }
        return result.take(limitPlusOne)
    }

    private fun listQuery(
        owner: IdentityUserId,
        cursorSortKey: String?,
        type: String?,
        limit: Int,
        startKey: Map<String, AttributeValue>?,
    ): QueryRequest {
        val values = HashMap<String, AttributeValue>()
        values[":pk"] = s(DynamoDbJournalIdempotencyRepositoryAdapter.partitionKey(owner.value))
        val condition = if (cursorSortKey == null) {
            values[":occ"] = s(OCC_PREFIX)
            "pk = :pk AND begins_with(sk, :occ)"
        } else {
            values[":low"] = s(OCC_PREFIX)
            values[":high"] = s(cursorSortKey)
            "pk = :pk AND sk BETWEEN :low AND :high"
        }
        val names = HashMap<String, String>()
        var filter: String? = null
        if (type != null) {
            names["#t"] = ATTR_TYPE
            values[":type"] = s(type)
            filter = "#t = :type"
        }
        val builder = QueryRequest.builder()
            .tableName(properties.tableName)
            .consistentRead(true)
            .scanIndexForward(false)
            .limit(limit)
            .keyConditionExpression(condition)
            .expressionAttributeValues(values)
        if (names.isNotEmpty()) builder.expressionAttributeNames(names)
        if (filter != null) builder.filterExpression(filter)
        if (!startKey.isNullOrEmpty()) builder.exclusiveStartKey(startKey)
        return builder.build()
    }

    private fun liveBody(owner: IdentityUserId, journalId: UUID): Map<String, AttributeValue>? {
        val item = try {
            client.getItem(
                GetItemRequest.builder()
                    .tableName(properties.tableName)
                    .key(DynamoDbJournalCreateUnitAdapter.journalKey(owner, journalId))
                    .consistentRead(true)
                    .build(),
            ).item()
        } catch (exception: SdkException) {
            throw readFailure("detail", exception)
        }
        if (item.isNullOrEmpty() || item.containsKey(ATTR_DELETED_AT)) return null
        return item
    }

    /** 본문을 가져온다. 호출자가 100개 이하로 나눠 넘기며, UnprocessedKeys는 유한 횟수만 재시도한다. */
    private fun batchGetBodies(owner: IdentityUserId, ids: List<UUID>): Map<UUID, Map<String, AttributeValue>> {
        val bodies = HashMap<UUID, Map<String, AttributeValue>>()
        for (chunk in ids.distinct().chunked(BATCH_LIMIT)) {
            var requestItems: Map<String, KeysAndAttributes> = mapOf(
                properties.tableName to KeysAndAttributes.builder()
                    .keys(chunk.map { DynamoDbJournalCreateUnitAdapter.journalKey(owner, it) })
                    .consistentRead(true)
                    .build(),
            )
            var attempt = 0
            while (true) {
                val response: BatchGetItemResponse = try {
                    client.batchGetItem(BatchGetItemRequest.builder().requestItems(requestItems).build())
                } catch (exception: SdkException) {
                    throw readFailure("batch-read", exception)
                }
                response.responses()[properties.tableName].orEmpty().forEach { item ->
                    bodies[UUID.fromString(str(item, ATTR_JOURNAL_ID))] = item
                }
                val unprocessed = response.unprocessedKeys().orEmpty().filterValues { it.keys().isNotEmpty() }
                if (unprocessed.isEmpty()) break
                attempt++
                if (attempt > maxUnprocessedRetries) {
                    // 부분 결과를 정상처럼 돌려주지 않는다.
                    throw TransientDataAccessResourceException("Journal read DynamoDB batch left unprocessed keys after retries.")
                }
                requestItems = unprocessed
                Thread.sleep(RETRY_BACKOFF_MILLIS * attempt)
            }
        }
        return bodies
    }

    private fun toListRecord(body: Map<String, AttributeValue>): JournalListRecord = JournalListRecord(
        journalId = UUID.fromString(str(body, ATTR_JOURNAL_ID)),
        type = str(body, ATTR_TYPE),
        occurredAtUtc = JournalTimeKey.instant(str(body, ATTR_OCCURRED_AT)),
        occurredLocalAt = JournalTimeKey.local(str(body, ATTR_OCCURRED_LOCAL_AT)),
        timeZone = str(body, ATTR_OCCURRED_TIME_ZONE),
        assetName = optStr(body, ATTR_ASSET_NAME),
        action = optStr(body, ATTR_ACTION),
        title = optStr(body, ATTR_TITLE),
    )

    private fun openQuestions(item: Map<String, AttributeValue>): List<String> =
        item[ATTR_OPEN_QUESTIONS]?.l()?.map { it.s() } ?: emptyList()

    private fun str(item: Map<String, AttributeValue>, name: String): String =
        item[name]?.s() ?: throw IllegalStateException("Journal item is missing $name.")

    private fun optStr(item: Map<String, AttributeValue>, name: String): String? = item[name]?.s()

    private fun s(value: String): AttributeValue = AttributeValue.builder().s(value).build()

    private fun readFailure(operationName: String, exception: SdkException): DataAccessException =
        translateDynamoDbFailure(operationName, exception, "Journal read")

    companion object {
        private const val BATCH_LIMIT = 100
        private const val INDEX_QUERY_LIMIT = 100
        /** 본문 BatchGetItem 한 번의 최소 키 수. 1개씩 읽으면 삭제가 많을 때 왕복이 폭증한다. */
        private const val MIN_BODY_BATCH = 25
        private const val RETRY_BACKOFF_MILLIS = 20L
        private const val OCC_PREFIX = "OCC#"
        private const val ATTR_SK_NAME = "sk"
        private const val JOURNAL_IDEMPOTENCY_STORE_FULL_KEY = "finance.journal.idempotency.store"
        private const val JOURNAL_CREATE_UNIT_DYNAMODB_FULL_KEY = "finance.journal.create-unit.dynamodb.enabled"

        private const val ATTR_JOURNAL_ID = DynamoDbJournalCreateUnitAdapter.ATTR_JOURNAL_ID
        private const val ATTR_TYPE = DynamoDbJournalCreateUnitAdapter.ATTR_TYPE
        private const val ATTR_OCCURRED_AT = DynamoDbJournalCreateUnitAdapter.ATTR_OCCURRED_AT
        private const val ATTR_OCCURRED_LOCAL_AT = DynamoDbJournalCreateUnitAdapter.ATTR_OCCURRED_LOCAL_AT
        private const val ATTR_OCCURRED_TIME_ZONE = DynamoDbJournalCreateUnitAdapter.ATTR_OCCURRED_TIME_ZONE
        private const val ATTR_CREATED_AT = DynamoDbJournalCreateUnitAdapter.ATTR_CREATED_AT
        private const val ATTR_UPDATED_AT = DynamoDbJournalCreateUnitAdapter.ATTR_UPDATED_AT
        private const val ATTR_REVISION = DynamoDbJournalCreateUnitAdapter.ATTR_REVISION
        private const val ATTR_DELETED_AT = DynamoDbJournalCreateUnitAdapter.ATTR_DELETED_AT
        private const val ATTR_ASSET_NAME = DynamoDbJournalCreateUnitAdapter.ATTR_ASSET_NAME
        private const val ATTR_ACTION = DynamoDbJournalCreateUnitAdapter.ATTR_ACTION
        private const val ATTR_REASONING = DynamoDbJournalCreateUnitAdapter.ATTR_REASONING
        private const val ATTR_EMOTION = DynamoDbJournalCreateUnitAdapter.ATTR_EMOTION
        private const val ATTR_TITLE = DynamoDbJournalCreateUnitAdapter.ATTR_TITLE
        private const val ATTR_KEY_CONTENT = DynamoDbJournalCreateUnitAdapter.ATTR_KEY_CONTENT
        private const val ATTR_OPEN_QUESTIONS = DynamoDbJournalCreateUnitAdapter.ATTR_OPEN_QUESTIONS

        /** 목록 키 문자열. 쓰기 쪽과 같은 형식이며 커서 경계로도 쓴다. */
        internal fun listSortKey(occurredAt: Instant, journalId: UUID): String =
            OCC_PREFIX + JournalTimeKey.ofInstant(occurredAt) + "#" + journalId
    }
}
