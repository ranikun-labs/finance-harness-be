package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JOURNAL_CREATE_OPERATION
import labs.ranikun.finance.journal.application.JournalCreateCommand
import labs.ranikun.finance.journal.application.JournalCreateUnitPort
import labs.ranikun.finance.journal.application.JournalCreateUnitRequest
import labs.ranikun.finance.journal.application.JournalCreateUnitResult
import labs.ranikun.finance.journal.application.JournalDeletedException
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.application.JournalNotFoundException
import labs.ranikun.finance.journal.domain.JournalIdempotencyRecord
import labs.ranikun.finance.journal.domain.JournalType
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.TransientDataAccessResourceException
import org.springframework.stereotype.Component
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.CancellationReason
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.Put
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

const val JOURNAL_CREATE_UNIT_DYNAMODB_PREFIX = "finance.journal.create-unit.dynamodb"
const val JOURNAL_CREATE_UNIT_DYNAMODB_ENABLED = "enabled"

/**
 * [JournalCreateUnitPort]의 DynamoDB 구현. 저널 본문 항목과 멱등성 기록 항목을 TransactWriteItems 한 번으로 쓴다.
 *
 * 항목 설계(같은 테이블, 같은 소유자 파티션 `USER#<owner>`, 멱등성 기록은 `IDEM#...`):
 * - 본문: SK `JOURNAL#<journalId>`. 속성: journalId, identityUserId, type, occurredAt, occurredLocalAt,
 *   occurredTimeZone, createdAt, updatedAt, revision(0), 그리고 유형별 필드
 *   (INVESTMENT: assetName, action, reasoning, emotion?; STUDY: title, keyContent, openQuestions[L]).
 *   type은 [JournalType.wireValue], 시각은 DynamoDB 쪽 고정 자릿수 문자열(마이크로초, UTC)로 쓴다.
 *   journalId 유일성은 소유자(파티션) 범위 안에서만 보장된다. 파티션이 다르면 같은 id가 공존할 수 있다.
 *   삭제 표시는 `deletedAt` 속성이다. 삭제와 복구는 [DynamoDbJournalMutationUnitAdapter]가 쓴다.
 * - 멱등성 기록: [DynamoDbJournalIdempotencyRepositoryAdapter]와 같은 키·속성.
 *
 * 트랜잭션 조건: 세 Put(본문·기록·목록) 모두 `attribute_not_exists(pk)`. 둘 중 하나라도 실패하면 아무것도 쓰이지 않는다.
 * 취소 사유 해석(항목 순서: 0=본문, 1=멱등성 기록):
 * - 멱등성 기록 `ConditionalCheckFailed`: 같은 키의 승자가 먼저 썼다 → [JournalIdempotencyNamespaceViolationException].
 *   서비스가 기존 복구 경로로 승자를 찾는다(JPA 구현과 같은 전파 방식).
 * - 본문 `ConditionalCheckFailed`: journalId 충돌(사실상 불가능). 아무것도 쓰이지 않았고 예외로 실패한다.
 * - `TransactionConflict`: 같은 항목을 건 다른 트랜잭션과 겹침. 승자가 이미 기록됐으면 승자 패배로 처리하고,
 *   아니면 일시 실패([TransientDataAccessResourceException])로 던져 호출자가 재시도하게 한다.
 * - `ThrottlingError`·`ProvisionedThroughputExceeded`: 유한 횟수 다시 시도하고([DynamoDbThrottleRetry]), 그래도 안 되면 일시 실패.
 *
 * 응답 유실 재시도: 쓰기 전 같은 키를 ConsistentRead로 먼저 조회하므로, 앞선 시도가 커밋됐으면 Replayed가 된다.
 * 트랜잭션 안에서 새 journalId를 만들기 때문에 자기 쓰기 판정은 별도로 두지 않는다.
 *
 * 민감 필드 암호화 조건은 RPL-424에서 정한다.
 *
 * 이 어댑터는 명시 플래그가 켜졌을 때만 등록되며 기본값은 꺼짐이다. 저널 DynamoDB 스위치는 모두 함께만 켤 수 있다
 * ([JournalDynamoDbSwitchGuard]). 동시 패자 복구([labs.ranikun.finance.journal.application.JournalIdempotencyRecovery])는
 * [requireActiveForReplay]로 이 저장소를 확인한다. 운영·DEV에서는 켜지 않는다.
 */
@Component
@ConditionalOnProperty(prefix = JOURNAL_CREATE_UNIT_DYNAMODB_PREFIX, name = [JOURNAL_CREATE_UNIT_DYNAMODB_ENABLED], havingValue = "true")
class DynamoDbJournalCreateUnitAdapter(
    private val client: DynamoDbClient,
    private val properties: JournalIdempotencyDynamoDbProperties,
    private val journalIdGenerator: JournalIdGenerator,
    private val clock: Clock,
    private val metrics: DynamoDbJournalMetrics = DynamoDbJournalMetrics.none(),
) : JournalCreateUnitPort {

    override fun create(request: JournalCreateUnitRequest): JournalCreateUnitResult =
        DynamoDbThrottleRetry("create", metrics).let { throttle -> throttle.observe { throttle.run { tryCreate(request) } } }

    private fun tryCreate(request: JournalCreateUnitRequest): JournalCreateUnitResult {
        val owner = request.owner
        val existing = findRecord(owner, request.idempotencyKey)
        if (existing != null) {
            if (existing.requestFingerprint != request.requestFingerprint) {
                return JournalCreateUnitResult.Conflict
            }
            requireActiveForReplay(owner, existing.journalId)
            return JournalCreateUnitResult.Replayed(existing.journalId)
        }

        val journalId = journalIdGenerator.generate()
        val now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
        val journalItem = journalItem(owner, journalId, request.command, now)
        val listItem = listItem(owner, request.command.occurredAt.occurredAt, journalId, request.command.typeWireValue())
        val idempotencyItem = idemKeyOf(owner, request.idempotencyKey) + mapOf(
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_IDENTITY_USER_ID to s(owner.value),
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_OPERATION to s(JOURNAL_CREATE_OPERATION),
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_IDEMPOTENCY_KEY to s(request.idempotencyKey),
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_REQUEST_FINGERPRINT to s(request.requestFingerprint),
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_JOURNAL_ID to s(journalId.toString()),
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_CREATED_AT to s(CREATED_AT_FORMAT.format(now)),
        )

        val transaction = TransactWriteItemsRequest.builder()
            .transactItems(
                TransactWriteItem.builder().put(putIfAbsent(journalItem)).build(),
                TransactWriteItem.builder().put(putIfAbsent(idempotencyItem)).build(),
                TransactWriteItem.builder().put(putIfAbsent(listItem)).build(),
            )
            // 저장된 뒤 응답만 유실돼 SDK가 다시 보내도 자기 기록을 다른 요청의 승자로 오해하지 않게 한다.
            .clientRequestToken(UUID.randomUUID().toString())
            .build()
        try {
            client.transactWriteItems(transaction)
        } catch (exception: TransactionCanceledException) {
            throw classifyCancellation(owner, request.idempotencyKey, exception)
        } catch (exception: SdkException) {
            throw translateDynamoDbFailure("create", exception)
        }
        return JournalCreateUnitResult.Created(journalId)
    }

    private fun findRecord(owner: IdentityUserId, idempotencyKey: String): JournalIdempotencyRecord? {
        val item = try {
            client.getItem(
                GetItemRequest.builder()
                    .tableName(properties.tableName)
                    .key(idemKeyOf(owner, idempotencyKey))
                    .consistentRead(true)
                    .build(),
            ).item()
        } catch (exception: SdkException) {
            throw translateDynamoDbFailure("find", exception)
        }
        if (item.isNullOrEmpty()) return null
        return JournalIdempotencyRecord(
            requestFingerprint = item.getValue(DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_REQUEST_FINGERPRINT).s(),
            journalId = UUID.fromString(item.getValue(DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_JOURNAL_ID).s()),
        )
    }

    /** 본문 항목을 ConsistentRead로 확인한다. 잠금은 없으며, 확인 뒤에 커밋된 삭제는 재생 뒤에 일어난 삭제로 본다. */
    override fun requireActiveForReplay(owner: IdentityUserId, journalId: UUID) {
        val item = try {
            client.getItem(
                GetItemRequest.builder()
                    .tableName(properties.tableName)
                    .key(journalKey(owner, journalId))
                    .consistentRead(true)
                    .build(),
            ).item()
        } catch (exception: SdkException) {
            throw translateDynamoDbFailure("replay", exception)
        }
        if (item.isNullOrEmpty()) {
            // 없는 저널이거나 남의 저널이다. 세 항목은 한 트랜잭션으로만 쓰이므로 재생 경로에서는 정상적으로 일어나지 않는다.
            // 응답은 404 그대로 두고 자료 불일치를 고정 코드로만 드러낸다. 식별자는 남기지 않는다.
            LOGGER.error("journal_idempotency_orphan")
            metrics.orphanFound("create")
            throw JournalNotFoundException()
        }
        if (item.containsKey(ATTR_DELETED_AT)) {
            throw JournalDeletedException(journalId, item[ATTR_REVISION]?.n()?.toLong() ?: 0L)
        }
    }

    private fun classifyCancellation(
        owner: IdentityUserId,
        idempotencyKey: String,
        exception: TransactionCanceledException,
    ): RuntimeException {
        val reasons: List<String> = exception.cancellationReasons().map(CancellationReason::code)
        val bodyReason = reasons.getOrNull(BODY_INDEX)
        val recordReason = reasons.getOrNull(RECORD_INDEX)
        val listReason = reasons.getOrNull(LIST_INDEX)
        return when {
            recordReason == CONDITIONAL_CHECK_FAILED -> JournalIdempotencyNamespaceViolationException()
            bodyReason == CONDITIONAL_CHECK_FAILED -> IllegalStateException("Journal id collided; nothing was written.")
            // 목록 항목 키는 (시각, id)라 충돌은 같은 id 재사용뿐이다. 정상 경로에서는 일어나지 않는다.
            listReason == CONDITIONAL_CHECK_FAILED -> IllegalStateException("Journal list key collided; nothing was written.")
            recordReason == TRANSACTION_CONFLICT -> {
                // 승자가 이미 기록됐으면 패자로 처리해 서비스가 승자를 찾게 한다. 아니면 재시도 가능한 일시 실패다.
                if (findRecord(owner, idempotencyKey) != null) {
                    JournalIdempotencyNamespaceViolationException()
                } else {
                    metrics.conflictExhausted("create")
                    TransientDataAccessResourceException(MESSAGE_TRANSIENT_CONFLICT)
                }
            }
            reasons.any { it in THROTTLING_REASONS } -> DynamoDbTransactionThrottledException(MESSAGE_THROTTLED)
            else -> DataAccessResourceFailureException("Journal create DynamoDB transaction was cancelled (code=TransactionCanceled).")
        }
    }

    private fun putIfAbsent(item: Map<String, AttributeValue>): Put = Put.builder()
        .tableName(properties.tableName)
        .item(item)
        .conditionExpression("attribute_not_exists(#pk)")
        .expressionAttributeNames(mapOf("#pk" to DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_PK))
        .build()

    private fun JournalCreateCommand.typeWireValue(): String = when (this) {
        is JournalCreateCommand.Investment -> JournalType.INVESTMENT.wireValue
        is JournalCreateCommand.Study -> JournalType.STUDY.wireValue
    }

    private fun journalItem(
        owner: IdentityUserId,
        journalId: UUID,
        command: JournalCreateCommand,
        now: Instant,
    ): Map<String, AttributeValue> {
        val time = command.occurredAt
        val common = journalKey(owner, journalId) + mapOf(
            ATTR_JOURNAL_ID to s(journalId.toString()),
            ATTR_IDENTITY_USER_ID to s(owner.value),
            ATTR_OCCURRED_AT to s(JournalTimeKey.ofInstant(time.occurredAt)),
            ATTR_OCCURRED_LOCAL_AT to s(JournalTimeKey.ofLocal(time.occurredLocalAt)),
            ATTR_OCCURRED_TIME_ZONE to s(time.occurredTimeZone),
            ATTR_CREATED_AT to s(CREATED_AT_FORMAT.format(now)),
            ATTR_UPDATED_AT to s(CREATED_AT_FORMAT.format(now)),
            ATTR_REVISION to AttributeValue.builder().n("0").build(),
        )
        val typed = when (command) {
            is JournalCreateCommand.Investment -> mapOf(
                ATTR_TYPE to s(JournalType.INVESTMENT.wireValue),
                ATTR_ASSET_NAME to s(command.assetName),
                ATTR_ACTION to s(command.action.wireValue),
                ATTR_REASONING to s(command.reasoning),
            ) + listOfNotNull(command.emotion?.let { ATTR_EMOTION to s(it.wireValue) }).toMap()

            is JournalCreateCommand.Study -> mapOf(
                ATTR_TYPE to s(JournalType.STUDY.wireValue),
                ATTR_TITLE to s(command.title),
                ATTR_KEY_CONTENT to s(command.keyContent),
                ATTR_OPEN_QUESTIONS to AttributeValue.builder()
                    .l(command.openQuestions.map { s(it) })
                    .build(),
            )
        }
        return common + typed
    }

    private fun s(value: String): AttributeValue = AttributeValue.builder().s(value).build()

    companion object {
        private val LOGGER = LoggerFactory.getLogger(DynamoDbJournalCreateUnitAdapter::class.java)

        const val ATTR_JOURNAL_ID = "journalId"
        const val ATTR_IDENTITY_USER_ID = "identityUserId"
        const val ATTR_TYPE = "type"
        const val ATTR_OCCURRED_AT = "occurredAt"
        const val ATTR_OCCURRED_LOCAL_AT = "occurredLocalAt"
        const val ATTR_OCCURRED_TIME_ZONE = "occurredTimeZone"
        const val ATTR_CREATED_AT = "createdAt"
        const val ATTR_UPDATED_AT = "updatedAt"
        const val ATTR_REVISION = "revision"
        const val ATTR_DELETED_AT = "deletedAt"
        const val ATTR_ASSET_NAME = "assetName"
        const val ATTR_ACTION = "action"
        const val ATTR_REASONING = "reasoning"
        const val ATTR_EMOTION = "emotion"
        const val ATTR_TITLE = "title"
        const val ATTR_KEY_CONTENT = "keyContent"
        const val ATTR_OPEN_QUESTIONS = "openQuestions"

        private const val BODY_INDEX = 0
        private const val RECORD_INDEX = 1
        private const val LIST_INDEX = 2
        internal const val CONDITIONAL_CHECK_FAILED = "ConditionalCheckFailed"
        internal const val TRANSACTION_CONFLICT = "TransactionConflict"
        internal val THROTTLING_REASONS = setOf("ThrottlingError", "ProvisionedThroughputExceeded")
        private const val MESSAGE_THROTTLED = "Journal create DynamoDB transaction was throttled."
        private const val MESSAGE_TRANSIENT_CONFLICT = "Journal create DynamoDB transaction conflicted with another write."

        private val CREATED_AT_FORMAT = DynamoDbJournalIdempotencyRepositoryAdapter.CREATED_AT_FORMAT

        internal fun idemKeyOf(owner: IdentityUserId, idempotencyKey: String): Map<String, AttributeValue> = mapOf(
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_PK to AttributeValue.builder()
                .s(DynamoDbJournalIdempotencyRepositoryAdapter.partitionKey(owner.value)).build(),
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_SK to AttributeValue.builder()
                .s(DynamoDbJournalIdempotencyRepositoryAdapter.sortKey(JOURNAL_CREATE_OPERATION, idempotencyKey)).build(),
        )

        /** 목록 항목 키. 시각은 UTC 고정 자릿수라 문자열 순서가 시간 순서와 같고, 같은 시각은 id 문자열 순서로 정해진다. */
        internal fun listKey(owner: IdentityUserId, occurredAt: Instant, journalId: UUID): Map<String, AttributeValue> = mapOf(
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_PK to AttributeValue.builder()
                .s(DynamoDbJournalIdempotencyRepositoryAdapter.partitionKey(owner.value)).build(),
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_SK to AttributeValue.builder()
                .s("OCC#" + JournalTimeKey.ofInstant(occurredAt) + "#" + journalId).build(),
        )

        /**
         * 목록 항목: 같은 소유자 파티션의 `OCC#<발생 시각 고정 자릿수>#<id>`. 기본 키 Query를 역순으로 읽으면 최신순이 된다.
         * 생성과 복구가 본문과 같은 트랜잭션으로 쓴다. 본문이 정본이며 목록 항목은 색인이다.
         */
        internal fun listItem(
            owner: IdentityUserId,
            occurredAt: Instant,
            journalId: UUID,
            type: String,
        ): Map<String, AttributeValue> = listKey(owner, occurredAt, journalId) + mapOf(
            ATTR_JOURNAL_ID to AttributeValue.builder().s(journalId.toString()).build(),
            ATTR_TYPE to AttributeValue.builder().s(type).build(),
        )

        internal fun journalKey(owner: IdentityUserId, journalId: UUID): Map<String, AttributeValue> = mapOf(
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_PK to AttributeValue.builder()
                .s(DynamoDbJournalIdempotencyRepositoryAdapter.partitionKey(owner.value)).build(),
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_SK to AttributeValue.builder()
                .s("JOURNAL#$journalId").build(),
        )
    }
}
