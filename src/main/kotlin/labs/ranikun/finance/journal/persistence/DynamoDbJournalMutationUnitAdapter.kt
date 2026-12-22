package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JOURNAL_MAX_REVISION
import labs.ranikun.finance.journal.application.JournalEditContent
import labs.ranikun.finance.journal.application.JournalEditUnitRequest
import labs.ranikun.finance.journal.application.JournalEditUnitResult
import labs.ranikun.finance.journal.application.JournalLifecycleTarget
import labs.ranikun.finance.journal.application.JournalMutationUnitPort
import labs.ranikun.finance.journal.application.JournalTransitionUnitRequest
import labs.ranikun.finance.journal.application.JournalTransitionUnitResult
import labs.ranikun.finance.journal.domain.JournalType
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Primary
import org.springframework.core.env.Environment
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.TransientDataAccessResourceException
import org.springframework.stereotype.Component
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.CancellationReason
import software.amazon.awssdk.services.dynamodb.model.Delete
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.Put
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import software.amazon.awssdk.services.dynamodb.model.TransactionInProgressException
import software.amazon.awssdk.services.dynamodb.model.Update
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

const val JOURNAL_MUTATION_DYNAMODB_PREFIX = "finance.journal.mutation.dynamodb"
const val JOURNAL_MUTATION_DYNAMODB_ENABLED = "enabled"

/**
 * [JournalMutationUnitPort]의 DynamoDB 구현. 기본은 꺼짐이다(`finance.journal.mutation.dynamodb.enabled=true`).
 * 같은 스위치가 [DynamoDbJournalDeletedListAdapter]도 켠다. 삭제 목록 항목을 이 어댑터가 쓰므로 둘을 따로 켤 수 없다.
 *
 * 본문 항목을 ConsistentRead로 읽어 판정한 뒤, 읽은 리비전과 삭제 상태를 조건으로 건 TransactWriteItems 한 번으로 쓴다.
 * - 수정: 본문만 갱신한다. 발생 시각과 유형은 수정할 수 없어 목록 항목의 키와 속성이 바뀌지 않는다.
 * - 삭제: 본문에 `deletedAt`을 쓰고, 활성 목록 항목 `OCC#`을 지우고, 삭제 목록 항목 `DEL#`을 만든다.
 * - 복구: 본문의 `deletedAt`을 지우고, `DEL#`을 지우고, `OCC#`을 다시 만든다.
 *
 * 조건은 본문에만 건다. 목록 항목은 본문과 같은 트랜잭션에서만 바뀌므로 본문 조건이 이기면 목록 쓰기도 유효하다.
 * 목록 쓰기에 조건이 없어서, 본문만 삭제 표시되고 `OCC#`이 남아 있는 기존 형식 항목도 그대로 복구된다.
 *
 * 본문 조건 실패와 `TransactionConflict`는 다른 쓰기와 겹쳤다는 뜻이다. 유한 횟수만큼 다시 읽어 처음부터 판정한다.
 * 그 밖의 취소는 다시 시도하지 않고 일시 실패(스로틀링)와 그 외 실패로 나눠 던진다.
 *
 * 응답 유실: 요청마다 ClientRequestToken을 붙여 SDK 내부 재전송이 두 번 적용되거나 자기 쓰기와 충돌하지 않게 한다.
 * 호출자의 재시도는 포트 계약(현재 리비전 = 기대 리비전 + 1이면 상태 확인)으로 처리한다. PostgreSQL 구현과 같이
 * 상태만 확인하며, 누가 그 상태를 만들었는지는 구분하지 않는다.
 *
 * SDK 예외는 원인을 붙이지 않는다. 메시지에 항목 내용이 섞일 수 있기 때문이다.
 */
@Component
@Primary
@ConditionalOnProperty(prefix = JOURNAL_MUTATION_DYNAMODB_PREFIX, name = [JOURNAL_MUTATION_DYNAMODB_ENABLED], havingValue = "true")
class DynamoDbJournalMutationUnitAdapter(
    private val client: DynamoDbClient,
    private val properties: JournalIdempotencyDynamoDbProperties,
    environment: Environment,
    private val clock: Clock,
) : JournalMutationUnitPort {

    init {
        // 생성이나 조회가 PostgreSQL이면 바꾼 저널이 다른 경로에서 보이지 않는다. 섞인 조합은 기동을 실패시킨다.
        requireSetting(environment, "finance.journal.idempotency.store", "dynamodb")
        requireSetting(environment, "finance.journal.create-unit.dynamodb.enabled", "true")
        requireSetting(environment, "finance.journal.read-store.dynamodb.enabled", "true")
    }

    override fun edit(request: JournalEditUnitRequest): JournalEditUnitResult =
        untilSettled("edit") { tryEdit(request) }

    override fun transition(request: JournalTransitionUnitRequest): JournalTransitionUnitResult =
        untilSettled("transition") { tryTransition(request) }

    private fun tryEdit(request: JournalEditUnitRequest): JournalEditUnitResult? {
        val body = findBody(request.owner, request.journalId, "edit")
        if (body == null || body.containsKey(ATTR_DELETED_AT)) return JournalEditUnitResult.NotFound

        val expected = request.change.expectedRevision()
        if (expected != revision(body) || expected == JOURNAL_MAX_REVISION) return JournalEditUnitResult.RevisionConflict

        val storedType = str(body, ATTR_TYPE)
        val type = JournalType.entries.firstOrNull { it.wireValue == storedType }
            ?: error("Unsupported persisted Journal type")
        val content = request.change.contentFor(type)
        check(content.type == type) { "Journal edit content does not match the persisted type" }

        val committed = write(
            "edit",
            bodyUpdate(request.owner, request.journalId, expected, deleted = false, now(), contentAttributes(content)),
        )
        return if (committed) JournalEditUnitResult.Applied(expected + 1) else null
    }

    private fun tryTransition(request: JournalTransitionUnitRequest): JournalTransitionUnitResult? {
        val owner = request.owner
        val journalId = request.journalId
        val expected = request.expectedRevision
        val body = findBody(owner, journalId, "transition") ?: return JournalTransitionUnitResult.NotFound
        val current = revision(body)
        val deleted = body.containsKey(ATTR_DELETED_AT)

        val alreadyInState = deleted == (request.target == JournalLifecycleTarget.DELETED)
        if (alreadyInState && expected < JOURNAL_MAX_REVISION && current == expected + 1) {
            return JournalTransitionUnitResult.AlreadyInState(current)
        }
        if (alreadyInState || current != expected || current == JOURNAL_MAX_REVISION) {
            return JournalTransitionUnitResult.RevisionConflict
        }

        // 본문 deletedAt과 삭제 목록 키는 이 값 하나에서 만든다. 복구가 본문 값으로 같은 키를 다시 계산한다.
        val now = now()
        val type = str(body, ATTR_TYPE)
        val occurredAt = JournalTimeKey.instant(str(body, ATTR_OCCURRED_AT))
        val committed = when (request.target) {
            JournalLifecycleTarget.DELETED -> write(
                "delete",
                bodyUpdate(owner, journalId, current, deleted = false, now, mapOf(ATTR_DELETED_AT to timestamp(now))),
                delete(DynamoDbJournalCreateUnitAdapter.listKey(owner, occurredAt, journalId)),
                put(DynamoDbJournalDeletedListAdapter.item(owner, journalId, type, current + 1, now)),
            )

            JournalLifecycleTarget.ACTIVE -> write(
                "restore",
                bodyUpdate(owner, journalId, current, deleted = true, now, mapOf(ATTR_DELETED_AT to null)),
                delete(DynamoDbJournalDeletedListAdapter.key(owner, Instant.parse(str(body, ATTR_DELETED_AT)), journalId)),
                put(DynamoDbJournalCreateUnitAdapter.listItem(owner, occurredAt, journalId, type)),
            )
        }
        return if (committed) JournalTransitionUnitResult.Applied(current + 1) else null
    }

    /** [attempt]가 null이면 다른 쓰기에 졌다는 뜻이다. 다시 읽어 판정하고, 계속 지면 일시 실패로 끝낸다. */
    private fun <T : Any> untilSettled(operationName: String, attempt: () -> T?): T {
        for (round in 1..MAX_ATTEMPTS) {
            attempt()?.let { return it }
            if (round < MAX_ATTEMPTS) Thread.sleep(RETRY_BACKOFF_MILLIS * round)
        }
        throw TransientDataAccessResourceException("$SUBJECT DynamoDB $operationName kept conflicting with other writes.")
    }

    private fun findBody(owner: IdentityUserId, journalId: UUID, operationName: String): Map<String, AttributeValue>? {
        val item = try {
            client.getItem(
                GetItemRequest.builder()
                    .tableName(properties.tableName)
                    .key(DynamoDbJournalCreateUnitAdapter.journalKey(owner, journalId))
                    .consistentRead(true)
                    .build(),
            ).item()
        } catch (exception: SdkException) {
            throw translateDynamoDbFailure("$operationName-read", exception, SUBJECT)
        }
        return item.takeUnless { it.isNullOrEmpty() }
    }

    /** 적용됐으면 true, 다른 쓰기에 져서 아무것도 쓰이지 않았으면 false. 본문 갱신은 항상 첫 항목이다. */
    private fun write(operationName: String, vararg items: TransactWriteItem): Boolean {
        val transaction = TransactWriteItemsRequest.builder()
            .transactItems(items.toList())
            .clientRequestToken(UUID.randomUUID().toString())
            .build()
        try {
            client.transactWriteItems(transaction)
            return true
        } catch (exception: TransactionCanceledException) {
            val reasons = exception.cancellationReasons().map(CancellationReason::code)
            if (reasons.getOrNull(BODY_INDEX) == DynamoDbJournalCreateUnitAdapter.CONDITIONAL_CHECK_FAILED ||
                DynamoDbJournalCreateUnitAdapter.TRANSACTION_CONFLICT in reasons
            ) {
                return false
            }
            if (reasons.any { it in DynamoDbJournalCreateUnitAdapter.THROTTLING_REASONS }) {
                throw TransientDataAccessResourceException("$SUBJECT DynamoDB $operationName transaction was throttled.")
            }
            throw DataAccessResourceFailureException(
                "$SUBJECT DynamoDB $operationName transaction was cancelled (code=TransactionCanceled).",
            )
        } catch (exception: TransactionInProgressException) {
            // 같은 토큰의 앞선 전송이 아직 처리 중이다. 결과를 모르므로 호출자가 같은 기대 리비전으로 다시 확인해야 한다.
            throw TransientDataAccessResourceException("$SUBJECT DynamoDB $operationName transaction is still in progress.")
        } catch (exception: SdkException) {
            throw translateDynamoDbFailure(operationName, exception, SUBJECT)
        }
    }

    /**
     * 본문 갱신. 리비전과 수정 시각은 항상 함께 바꾼다. [deleted]는 갱신 전에 기대하는 삭제 상태다.
     * [changes]에서 값이 null이면 속성을 지운다.
     */
    private fun bodyUpdate(
        owner: IdentityUserId,
        journalId: UUID,
        expected: Long,
        deleted: Boolean,
        now: Instant,
        changes: Map<String, AttributeValue?>,
    ): TransactWriteItem {
        val sets = LinkedHashMap<String, AttributeValue>()
        val removes = ArrayList<String>()
        changes.forEach { (name, value) -> if (value == null) removes.add(name) else sets[name] = value }
        sets[ATTR_REVISION] = n(expected + 1)
        sets[ATTR_UPDATED_AT] = timestamp(now)

        // 속성 이름에 예약어(action 등)가 섞이므로 모두 자리표시자로 쓴다.
        val setExpression = "SET " + sets.keys.joinToString { "#$it = :$it" }
        val removeExpression = if (removes.isEmpty()) "" else " REMOVE " + removes.joinToString { "#$it" }
        val stateFunction = if (deleted) "attribute_exists" else "attribute_not_exists"
        val update = Update.builder()
            .tableName(properties.tableName)
            .key(DynamoDbJournalCreateUnitAdapter.journalKey(owner, journalId))
            .updateExpression(setExpression + removeExpression)
            .conditionExpression("#$ATTR_REVISION = :expected AND $stateFunction(#$ATTR_DELETED_AT)")
            .expressionAttributeNames((sets.keys + removes + ATTR_DELETED_AT).associateBy { "#$it" })
            .expressionAttributeValues(sets.mapKeys { ":${it.key}" } + (":expected" to n(expected)))
            .build()
        return TransactWriteItem.builder().update(update).build()
    }

    private fun contentAttributes(content: JournalEditContent): Map<String, AttributeValue?> = when (content) {
        is JournalEditContent.Investment -> mapOf(
            DynamoDbJournalCreateUnitAdapter.ATTR_ASSET_NAME to s(content.assetName),
            DynamoDbJournalCreateUnitAdapter.ATTR_ACTION to s(content.action.wireValue),
            DynamoDbJournalCreateUnitAdapter.ATTR_REASONING to s(content.reasoning),
            DynamoDbJournalCreateUnitAdapter.ATTR_EMOTION to content.emotion?.let { s(it.wireValue) },
        )

        is JournalEditContent.Study -> mapOf(
            DynamoDbJournalCreateUnitAdapter.ATTR_TITLE to s(content.title),
            DynamoDbJournalCreateUnitAdapter.ATTR_KEY_CONTENT to s(content.keyContent),
            DynamoDbJournalCreateUnitAdapter.ATTR_OPEN_QUESTIONS to
                AttributeValue.builder().l(content.openQuestions.map { s(it) }).build(),
        )
    }

    private fun put(item: Map<String, AttributeValue>): TransactWriteItem =
        TransactWriteItem.builder().put(Put.builder().tableName(properties.tableName).item(item).build()).build()

    private fun delete(key: Map<String, AttributeValue>): TransactWriteItem =
        TransactWriteItem.builder().delete(Delete.builder().tableName(properties.tableName).key(key).build()).build()

    private fun now(): Instant = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)

    private fun revision(body: Map<String, AttributeValue>): Long =
        body[ATTR_REVISION]?.n()?.toLong() ?: throw IllegalStateException("Journal item is missing $ATTR_REVISION.")

    private fun str(item: Map<String, AttributeValue>, name: String): String =
        item[name]?.s() ?: throw IllegalStateException("Journal item is missing $name.")

    private fun s(value: String): AttributeValue = AttributeValue.builder().s(value).build()

    private fun n(value: Long): AttributeValue = AttributeValue.builder().n(value.toString()).build()

    private fun timestamp(value: Instant): AttributeValue =
        s(DynamoDbJournalIdempotencyRepositoryAdapter.CREATED_AT_FORMAT.format(value))

    private fun requireSetting(environment: Environment, key: String, expected: String) {
        check(environment.getProperty(key) == expected) {
            "finance.journal.mutation.dynamodb.enabled=true 는 $key=$expected 와 함께 켜야 한다."
        }
    }

    companion object {
        /** 처음 시도를 포함한 횟수. 같은 저널을 동시에 바꾸는 요청은 적으므로 짧게 끝낸다. */
        internal const val MAX_ATTEMPTS = 5
        private const val RETRY_BACKOFF_MILLIS = 20L
        private const val BODY_INDEX = 0
        private const val SUBJECT = "Journal mutation"

        private const val ATTR_TYPE = DynamoDbJournalCreateUnitAdapter.ATTR_TYPE
        private const val ATTR_OCCURRED_AT = DynamoDbJournalCreateUnitAdapter.ATTR_OCCURRED_AT
        private const val ATTR_UPDATED_AT = DynamoDbJournalCreateUnitAdapter.ATTR_UPDATED_AT
        private const val ATTR_REVISION = DynamoDbJournalCreateUnitAdapter.ATTR_REVISION
        private const val ATTR_DELETED_AT = DynamoDbJournalCreateUnitAdapter.ATTR_DELETED_AT
    }
}
