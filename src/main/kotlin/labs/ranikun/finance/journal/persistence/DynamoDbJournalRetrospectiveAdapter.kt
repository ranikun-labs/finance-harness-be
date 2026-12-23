package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalRetrospective
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendRequest
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendResult
import labs.ranikun.finance.journal.application.JournalRetrospectivePort
import labs.ranikun.finance.journal.application.RetrospectiveContent
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.TransientDataAccessResourceException
import org.springframework.stereotype.Component
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest
import software.amazon.awssdk.services.dynamodb.model.CancellationReason
import software.amazon.awssdk.services.dynamodb.model.ConditionCheck
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes
import software.amazon.awssdk.services.dynamodb.model.Put
import software.amazon.awssdk.services.dynamodb.model.QueryRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import software.amazon.awssdk.services.dynamodb.model.TransactionInProgressException
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

const val JOURNAL_RETROSPECTIVE_DYNAMODB_PREFIX = "finance.journal.retrospective.dynamodb"
const val JOURNAL_RETROSPECTIVE_DYNAMODB_ENABLED = "enabled"

/**
 * [JournalRetrospectivePort]의 DynamoDB 구현. 기본은 꺼짐이다(`finance.journal.retrospective.dynamodb.enabled=true`).
 *
 * 소유자 파티션에 세 항목을 한 트랜잭션으로 만든다. 만든 뒤에는 바꾸거나 지우지 않는다.
 * - 본문: `RETRO#<journalId>#<retrospectiveId>`
 * - 시간순 목록: `RETROAT#<journalId>#<생성 시각 고정폭>#<retrospectiveId>`
 * - 멱등 기록: `IDEM#journal.retrospective.append.v1#<journalId>#<key>`
 *
 * 저널 본문은 조건 확인만 한다(리비전 일치, 삭제되지 않음). 회고는 저널을 바꾸지 않는다.
 *
 * 추가는 저널 → 멱등 기록 순서로 ConsistentRead한 뒤 판정하고 쓴다. 저널이나 멱등 기록의 조건이 실패하거나
 * `TransactionConflict`이면 아무것도 쓰이지 않은 것이므로 유한 횟수만큼 다시 읽어 처음부터 판정한다.
 * 키가 다른 동시 추가도 같은 저널 항목을 확인하므로 충돌할 수 있고, 이 재시도로 모두 저장된다.
 *
 * 결과를 모르는 실패(응답 유실, 처리 중)는 추가나 재생으로 답하지 않고 예외로 끝낸다. 호출자가 같은 키로 다시 부르면
 * 저장됐을 때는 재생, 아닐 때는 새로 추가된다.
 *
 * 읽기는 저널이 활성인지 먼저 확인한다. 회고는 활성 저널에만 더해지고 사라지지 않으므로, 확인 뒤에 저널이 삭제돼도
 * 결과는 삭제 직전의 상태와 같다.
 *
 * SDK 예외는 원인을 붙이지 않는다. 메시지에 항목 내용이 섞일 수 있기 때문이다.
 */
@Component
@ConditionalOnProperty(
    prefix = JOURNAL_RETROSPECTIVE_DYNAMODB_PREFIX,
    name = [JOURNAL_RETROSPECTIVE_DYNAMODB_ENABLED],
    havingValue = "true",
)
class DynamoDbJournalRetrospectiveAdapter(
    private val client: DynamoDbClient,
    private val properties: JournalIdempotencyDynamoDbProperties,
    private val clock: Clock,
    private val metrics: DynamoDbJournalMetrics = DynamoDbJournalMetrics.none(),
) : JournalRetrospectivePort {

    override fun append(request: JournalRetrospectiveAppendRequest): JournalRetrospectiveAppendResult =
        DynamoDbConflictRetry.untilSettled(SUBJECT, "append", metrics) { tryAppend(request) }

    override fun list(owner: IdentityUserId, journalId: UUID, limit: Int): List<JournalRetrospective>? {
        activeJournal(owner, journalId, "list") ?: return null
        val ids = listIds(owner, journalId, limit)
        val bodies = ids.chunked(BATCH_LIMIT).flatMap { batchGet(owner, journalId, it) }.associateBy { it.retrospectiveId }
        // 본문과 목록 항목은 함께만 쓰이고 지워지지 않는다. 본문이 없으면 자료가 깨진 것이므로 조용히 빼지 않는다.
        return ids.map { bodies[it] ?: throw missingBody(DynamoDbJournalMetrics.RETROSPECTIVE_LIST, "list item") }
    }

    override fun detail(owner: IdentityUserId, journalId: UUID, retrospectiveId: UUID): JournalRetrospective? {
        activeJournal(owner, journalId, "detail") ?: return null
        return findBody(owner, journalId, retrospectiveId, "detail")
    }

    /** 다른 쓰기에 져서 아무것도 쓰지 않았으면 null이다. 저널을 멱등 기록보다 먼저 읽어야 판정 순서가 포트 계약과 같다. */
    private fun tryAppend(request: JournalRetrospectiveAppendRequest): JournalRetrospectiveAppendResult? {
        val (owner, journalId) = request
        val journal = activeJournal(owner, journalId, "append") ?: return JournalRetrospectiveAppendResult.NotFound

        val record = getItem(idempotencyKey(owner, journalId, request.idempotencyKey), "append")
        if (record != null) {
            val previous = findBody(owner, journalId, UUID.fromString(str(record, ATTR_RETROSPECTIVE_ID)), "append")
                ?: throw missingBody("append", "idempotency item")
            return if (previous.content == request.content) {
                JournalRetrospectiveAppendResult.Replayed(previous)
            } else {
                JournalRetrospectiveAppendResult.KeyReused
            }
        }
        if (num(journal, DynamoDbJournalCreateUnitAdapter.ATTR_REVISION) != request.content.sourceRevision) {
            return JournalRetrospectiveAppendResult.RevisionConflict
        }

        val retrospective = JournalRetrospective(
            request.retrospectiveId,
            journalId,
            Instant.now(clock).truncatedTo(ChronoUnit.MICROS),
            request.content,
        )
        return if (write(request, retrospective)) JournalRetrospectiveAppendResult.Appended(retrospective) else null
    }

    /** 요청마다 한 번만 센다. 응답은 일반 서버 오류 그대로다. */
    private fun missingBody(operation: String, source: String): IllegalStateException {
        metrics.orphanFound(operation)
        return IllegalStateException("$SUBJECT $source has no body item.")
    }

    /** 저장됐으면 true, 저널 변경이나 같은 키의 승자에게 져서 아무것도 쓰이지 않았으면 false. */
    private fun write(request: JournalRetrospectiveAppendRequest, retrospective: JournalRetrospective): Boolean {
        val owner = request.owner
        val transaction = TransactWriteItemsRequest.builder()
            .transactItems(
                journalUnchanged(owner, retrospective.journalId, retrospective.content.sourceRevision),
                putIfAbsent(idempotencyItem(owner, request.idempotencyKey, retrospective)),
                putIfAbsent(bodyItem(owner, retrospective)),
                putIfAbsent(listItem(owner, retrospective)),
            )
            // SDK 내부 재전송이 자기 쓰기와 충돌해 실패로 보이지 않게 한다.
            .clientRequestToken(UUID.randomUUID().toString())
            .build()
        try {
            client.transactWriteItems(transaction)
            return true
        } catch (exception: TransactionCanceledException) {
            val reasons = exception.cancellationReasons().map(CancellationReason::code)
            val conditionFailed = DynamoDbJournalCreateUnitAdapter.CONDITIONAL_CHECK_FAILED
            if (reasons.getOrNull(JOURNAL_INDEX) == conditionFailed ||
                reasons.getOrNull(RECORD_INDEX) == conditionFailed ||
                DynamoDbJournalCreateUnitAdapter.TRANSACTION_CONFLICT in reasons
            ) {
                return false
            }
            if (conditionFailed in reasons) {
                throw DataIntegrityViolationException("$SUBJECT id collided; nothing was written.")
            }
            if (reasons.any { it in DynamoDbJournalCreateUnitAdapter.THROTTLING_REASONS }) {
                throw DynamoDbTransactionThrottledException("$SUBJECT DynamoDB append transaction was throttled.")
            }
            throw DataAccessResourceFailureException("$SUBJECT DynamoDB append transaction was cancelled (code=TransactionCanceled).")
        } catch (exception: TransactionInProgressException) {
            throw TransientDataAccessResourceException("$SUBJECT DynamoDB append transaction is still in progress.")
        } catch (exception: SdkException) {
            throw translateDynamoDbFailure("append", exception, SUBJECT)
        }
    }

    private fun activeJournal(owner: IdentityUserId, journalId: UUID, operationName: String): Map<String, AttributeValue>? =
        getItem(DynamoDbJournalCreateUnitAdapter.journalKey(owner, journalId), operationName)
            ?.takeUnless { it.containsKey(DynamoDbJournalCreateUnitAdapter.ATTR_DELETED_AT) }

    private fun findBody(owner: IdentityUserId, journalId: UUID, retrospectiveId: UUID, operationName: String): JournalRetrospective? =
        getItem(bodyKey(owner, journalId, retrospectiveId), operationName)?.let(::toRetrospective)

    private fun getItem(key: Map<String, AttributeValue>, operationName: String): Map<String, AttributeValue>? =
        reading(operationName) {
            client.getItem(GetItemRequest.builder().tableName(properties.tableName).key(key).consistentRead(true).build())
        }.item().takeUnless { it.isNullOrEmpty() }

    private fun listIds(owner: IdentityUserId, journalId: UUID, limit: Int): List<UUID> {
        val ids = ArrayList<UUID>()
        var startKey: Map<String, AttributeValue>? = null
        while (ids.size < limit) {
            val query = QueryRequest.builder()
                .tableName(properties.tableName)
                .consistentRead(true)
                .scanIndexForward(false)
                .limit(limit - ids.size)
                .keyConditionExpression("pk = :pk AND begins_with(sk, :prefix)")
                .expressionAttributeValues(mapOf(":pk" to s(partitionKey(owner)), ":prefix" to s("$LIST_PREFIX$journalId#")))
            startKey?.let { query.exclusiveStartKey(it) }
            val page = reading("list") { client.query(query.build()) }
            page.items().mapTo(ids) { UUID.fromString(str(it, ATTR_RETROSPECTIVE_ID)) }
            // 한 페이지가 요청 수보다 일찍 잘릴 수 있으므로 LastEvaluatedKey가 없을 때만 끝이다.
            startKey = page.lastEvaluatedKey().takeUnless { it.isNullOrEmpty() } ?: break
        }
        return ids
    }

    private fun batchGet(owner: IdentityUserId, journalId: UUID, ids: List<UUID>): List<JournalRetrospective> {
        val found = ArrayList<JournalRetrospective>()
        var pending = mapOf(
            properties.tableName to
                KeysAndAttributes.builder().keys(ids.map { bodyKey(owner, journalId, it) }).consistentRead(true).build(),
        )
        for (round in 1..DynamoDbConflictRetry.MAX_ATTEMPTS) {
            val response = reading("batch-read") { client.batchGetItem(BatchGetItemRequest.builder().requestItems(pending).build()) }
            response.responses()[properties.tableName].orEmpty().mapTo(found, ::toRetrospective)
            pending = response.unprocessedKeys().orEmpty().filterValues { it.keys().isNotEmpty() }
            if (pending.isEmpty()) {
                if (round > 1) metrics.throttleRecovered(DynamoDbJournalMetrics.RETROSPECTIVE_LIST)
                return found
            }
            if (round < DynamoDbConflictRetry.MAX_ATTEMPTS) metrics.throttleRetried(DynamoDbJournalMetrics.RETROSPECTIVE_LIST)
            DynamoDbConflictRetry.pauseAfter(round)
        }
        // 부분 결과를 정상처럼 돌려주지 않는다. 호출 자체는 성공이라 호출 지표에는 드러나지 않는다.
        metrics.batchExhausted(DynamoDbJournalMetrics.RETROSPECTIVE_LIST)
        metrics.throttleExhausted(DynamoDbJournalMetrics.RETROSPECTIVE_LIST)
        throw TransientDataAccessResourceException("$SUBJECT DynamoDB batch left unprocessed keys after retries.")
    }

    private inline fun <T> reading(operationName: String, call: () -> T): T = try {
        call()
    } catch (exception: SdkException) {
        throw translateDynamoDbFailure("$operationName-read", exception, SUBJECT)
    }

    private fun journalUnchanged(owner: IdentityUserId, journalId: UUID, revision: Long): TransactWriteItem {
        // 항목이 없으면 리비전 비교가 거짓이므로 존재 조건을 따로 두지 않는다.
        val check = ConditionCheck.builder()
            .tableName(properties.tableName)
            .key(DynamoDbJournalCreateUnitAdapter.journalKey(owner, journalId))
            .conditionExpression("#revision = :expected AND attribute_not_exists(#deletedAt)")
            .expressionAttributeNames(
                mapOf(
                    "#revision" to DynamoDbJournalCreateUnitAdapter.ATTR_REVISION,
                    "#deletedAt" to DynamoDbJournalCreateUnitAdapter.ATTR_DELETED_AT,
                ),
            )
            .expressionAttributeValues(mapOf(":expected" to n(revision)))
            .build()
        return TransactWriteItem.builder().conditionCheck(check).build()
    }

    private fun putIfAbsent(item: Map<String, AttributeValue>): TransactWriteItem {
        val put = Put.builder().tableName(properties.tableName).item(item).conditionExpression("attribute_not_exists(pk)").build()
        return TransactWriteItem.builder().put(put).build()
    }

    private fun toRetrospective(item: Map<String, AttributeValue>) = JournalRetrospective(
        retrospectiveId = UUID.fromString(str(item, ATTR_RETROSPECTIVE_ID)),
        journalId = UUID.fromString(str(item, ATTR_JOURNAL_ID)),
        createdAt = Instant.parse(str(item, ATTR_CREATED_AT)),
        content = RetrospectiveContent(
            num(item, ATTR_SOURCE_REVISION),
            str(item, ATTR_BODY),
            item[ATTR_OUTCOME_OBSERVATION]?.s(),
            item[ATTR_DECISION_QUALITY]?.s(),
            item[ATTR_NEXT_CHECK]?.s(),
        ),
    )

    private fun str(item: Map<String, AttributeValue>, name: String): String =
        item[name]?.s() ?: throw IllegalStateException("Journal retrospective item is missing $name.")

    private fun num(item: Map<String, AttributeValue>, name: String): Long =
        item[name]?.n()?.toLong() ?: throw IllegalStateException("Journal retrospective item is missing $name.")

    companion object {
        internal const val APPEND_OPERATION = "journal.retrospective.append.v1"
        private const val BATCH_LIMIT = 100
        private const val JOURNAL_INDEX = 0
        private const val RECORD_INDEX = 1
        private const val SUBJECT = "Journal retrospective"
        private const val BODY_PREFIX = "RETRO#"
        private const val LIST_PREFIX = "RETROAT#"

        private const val ATTR_JOURNAL_ID = DynamoDbJournalCreateUnitAdapter.ATTR_JOURNAL_ID
        private const val ATTR_CREATED_AT = DynamoDbJournalCreateUnitAdapter.ATTR_CREATED_AT
        private const val ATTR_RETROSPECTIVE_ID = "retrospectiveId"
        private const val ATTR_SOURCE_REVISION = "sourceRevision"
        private const val ATTR_BODY = "body"
        private const val ATTR_OUTCOME_OBSERVATION = "outcomeObservation"
        private const val ATTR_DECISION_QUALITY = "decisionQuality"
        private const val ATTR_NEXT_CHECK = "nextCheck"

        internal fun bodyKey(owner: IdentityUserId, journalId: UUID, retrospectiveId: UUID): Map<String, AttributeValue> =
            key(owner, "$BODY_PREFIX$journalId#$retrospectiveId")

        internal fun idempotencyKey(owner: IdentityUserId, journalId: UUID, key: String): Map<String, AttributeValue> =
            key(
                owner,
                DynamoDbJournalIdempotencyRepositoryAdapter.sortKey(APPEND_OPERATION, journalId.toString()) +
                    "#" + DynamoDbJournalIdempotencyRepositoryAdapter.escape(key),
            )

        internal fun bodyItem(owner: IdentityUserId, retrospective: JournalRetrospective): Map<String, AttributeValue> {
            val content = retrospective.content
            val optional = mapOf(
                ATTR_OUTCOME_OBSERVATION to content.outcomeObservation,
                ATTR_DECISION_QUALITY to content.decisionQuality,
                ATTR_NEXT_CHECK to content.nextCheck,
            )
            return bodyKey(owner, retrospective.journalId, retrospective.retrospectiveId) + mapOf(
                ATTR_RETROSPECTIVE_ID to s(retrospective.retrospectiveId.toString()),
                ATTR_JOURNAL_ID to s(retrospective.journalId.toString()),
                ATTR_CREATED_AT to createdAt(retrospective),
                ATTR_SOURCE_REVISION to n(content.sourceRevision),
                ATTR_BODY to s(content.body),
            ) + optional.mapNotNull { (name, value) -> value?.let { name to s(it) } }
        }

        internal fun listItem(owner: IdentityUserId, retrospective: JournalRetrospective): Map<String, AttributeValue> {
            val id = retrospective.retrospectiveId
            return key(owner, "$LIST_PREFIX${retrospective.journalId}#${JournalTimeKey.ofInstant(retrospective.createdAt)}#$id") +
                (ATTR_RETROSPECTIVE_ID to s(id.toString()))
        }

        internal fun idempotencyItem(
            owner: IdentityUserId,
            key: String,
            retrospective: JournalRetrospective,
        ): Map<String, AttributeValue> = idempotencyKey(owner, retrospective.journalId, key) + mapOf(
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_IDENTITY_USER_ID to s(owner.value),
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_OPERATION to s(APPEND_OPERATION),
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_IDEMPOTENCY_KEY to s(key),
            ATTR_JOURNAL_ID to s(retrospective.journalId.toString()),
            ATTR_RETROSPECTIVE_ID to s(retrospective.retrospectiveId.toString()),
            ATTR_CREATED_AT to createdAt(retrospective),
        )

        private fun key(owner: IdentityUserId, sortKey: String): Map<String, AttributeValue> = mapOf(
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_PK to s(partitionKey(owner)),
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_SK to s(sortKey),
        )

        private fun partitionKey(owner: IdentityUserId): String = DynamoDbJournalIdempotencyRepositoryAdapter.partitionKey(owner.value)

        private fun createdAt(retrospective: JournalRetrospective): AttributeValue =
            s(DynamoDbJournalIdempotencyRepositoryAdapter.CREATED_AT_FORMAT.format(retrospective.createdAt))

        private fun s(value: String): AttributeValue = AttributeValue.builder().s(value).build()

        private fun n(value: Long): AttributeValue = AttributeValue.builder().n(value.toString()).build()
    }
}
