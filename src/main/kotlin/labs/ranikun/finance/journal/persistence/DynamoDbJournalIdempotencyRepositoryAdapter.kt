package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.domain.JournalIdempotencyRecord
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.TransientDataAccessResourceException
import org.springframework.stereotype.Repository
import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputExceededException
import software.amazon.awssdk.services.dynamodb.model.ReturnValuesOnConditionCheckFailure
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * [JournalIdempotencyRepository]의 DynamoDB 구현. `finance.journal.idempotency.store=dynamodb`일 때만 등록된다.
 *
 * 키 설계: PK `USER#<owner>`, SK `IDEM#<operation>#<key>`. 항목에는 관계형 행으로 되돌릴 수 있도록
 * owner·operation·key·fingerprint·journalId·createdAt(마이크로초 고정 소수 UTC 문자열)을 모두 둔다. TTL은 없다.
 *
 * 동시성: save는 `attribute_not_exists`를 건 PutItem이라 같은 키의 쓰기 중 하나만 성공한다.
 * 패배한 쓰기는 [JournalIdempotencyNamespaceViolationException]으로 바뀌어 기존 복구 경로를 탄다.
 *
 * 알려진 차이(PostgreSQL과 다름, 의도적으로 재현하지 않음):
 * - journal_id의 유일성과 journals 외래키는 DynamoDB 어댑터가 강제하지 않는다. journal id는 서버가 만든 UUIDv7이라
 *   실제 충돌 가능성은 낮지만, 이 어댑터 단독으로는 보장되지 않는다. 저널 행과 묶는 단일 트랜잭션 전환 때 다룬다.
 * - createdAt은 마이크로초로 절삭해 저장한다(Instant의 나노초 이하는 버린다).
 */
@Repository
@ConditionalOnProperty(prefix = JOURNAL_IDEMPOTENCY_STORE_PREFIX, name = [JOURNAL_IDEMPOTENCY_STORE_NAME], havingValue = "dynamodb")
class DynamoDbJournalIdempotencyRepositoryAdapter(
    private val client: DynamoDbClient,
    private val properties: JournalIdempotencyDynamoDbProperties,
) : JournalIdempotencyRepository {

    override fun find(
        owner: IdentityUserId,
        operation: String,
        idempotencyKey: String,
    ): JournalIdempotencyRecord? {
        val response = try {
            client.getItem(
                GetItemRequest.builder()
                    .tableName(properties.tableName)
                    .key(keyOf(owner, operation, idempotencyKey))
                    .consistentRead(true)
                    .build(),
            )
        } catch (exception: SdkException) {
            throw translate("find", exception)
        }
        val item = response.item()
        if (item.isNullOrEmpty()) {
            return null
        }
        return JournalIdempotencyRecord(
            requestFingerprint = stringAttribute(item, ATTR_REQUEST_FINGERPRINT),
            journalId = UUID.fromString(stringAttribute(item, ATTR_JOURNAL_ID)),
        )
    }

    override fun save(
        owner: IdentityUserId,
        operation: String,
        idempotencyKey: String,
        requestFingerprint: String,
        journalId: UUID,
        createdAt: Instant,
    ) {
        val item = keyOf(owner, operation, idempotencyKey) + mapOf(
            ATTR_IDENTITY_USER_ID to s(owner.value),
            ATTR_OPERATION to s(operation),
            ATTR_IDEMPOTENCY_KEY to s(idempotencyKey),
            ATTR_REQUEST_FINGERPRINT to s(requestFingerprint),
            ATTR_JOURNAL_ID to s(journalId.toString()),
            ATTR_CREATED_AT to s(CREATED_AT_FORMAT.format(createdAt.truncatedTo(ChronoUnit.MICROS))),
        )
        try {
            client.putItem(
                PutItemRequest.builder()
                    .tableName(properties.tableName)
                    .item(item)
                    .conditionExpression("attribute_not_exists(#pk)")
                    .expressionAttributeNames(mapOf("#pk" to ATTR_PK))
                    // 응답 유실 재시도: 조건 실패 시 기존 항목을 받아 "이번 요청이 이미 쓴 기록인지" 판정한다.
                    .returnValuesOnConditionCheckFailure(ReturnValuesOnConditionCheckFailure.ALL_OLD)
                    .build(),
            )
        } catch (exception: ConditionalCheckFailedException) {
            if (isSameWrite(exception.item(), journalId, requestFingerprint)) {
                // 앞선 PutItem이 저장됐지만 응답이 유실된 재시도다. 같은 저널·같은 지문이면 성공으로 본다.
                return
            }
            // 원인 예외는 붙이지 않는다. SDK 메시지가 항목 내용을 담을 수 있어 로그로 새는 것을 막는다.
            throw JournalIdempotencyNamespaceViolationException()
        } catch (exception: SdkException) {
            throw translate("save", exception)
        }
    }

    /** 기존 항목이 이번 요청과 같은 journalId·fingerprint를 가진 자기 쓰기인지 본다. 다른 항목이면 중복이다. */
    private fun isSameWrite(existing: Map<String, AttributeValue>?, journalId: UUID, requestFingerprint: String): Boolean {
        if (existing.isNullOrEmpty()) return false
        return existing[ATTR_JOURNAL_ID]?.s() == journalId.toString() &&
            existing[ATTR_REQUEST_FINGERPRINT]?.s() == requestFingerprint
    }

    private fun keyOf(owner: IdentityUserId, operation: String, idempotencyKey: String): Map<String, AttributeValue> = mapOf(
        ATTR_PK to s(partitionKey(owner.value)),
        ATTR_SK to s(sortKey(operation, idempotencyKey)),
    )

    /** SDK 예외는 원인을 붙이지 않고 오류 코드만 남긴다. 키·항목 값이 메시지에 섞이지 않게 하기 위해서다. */
    private fun translate(operationName: String, exception: SdkException): DataAccessException =
        translateDynamoDbFailure(operationName, exception)

    private fun stringAttribute(item: Map<String, AttributeValue>, name: String): String =
        item[name]?.s() ?: throw IllegalStateException("Journal idempotency item is missing $name.")

    private fun s(value: String): AttributeValue = AttributeValue.builder().s(value).build()

    companion object {
        const val ATTR_PK = "pk"
        const val ATTR_SK = "sk"
        const val ATTR_IDENTITY_USER_ID = "identityUserId"
        const val ATTR_OPERATION = "operation"
        const val ATTR_IDEMPOTENCY_KEY = "idempotencyKey"
        const val ATTR_REQUEST_FINGERPRINT = "requestFingerprint"
        const val ATTR_JOURNAL_ID = "journalId"
        const val ATTR_CREATED_AT = "createdAt"

        internal val CREATED_AT_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC)

        /**
         * 구성 요소의 `%`와 `#`을 이스케이프해 단일 구분자 `#`의 결합이 단사(injective)가 되게 한다.
         * 예: operation `a#b`·key `c`와 operation `a`·key `b#c`가 같은 SK가 되지 않는다.
         */
        internal fun partitionKey(owner: String): String = "USER#${escape(owner)}"

        internal fun sortKey(operation: String, idempotencyKey: String): String =
            "IDEM#${escape(operation)}#${escape(idempotencyKey)}"

        internal fun escape(value: String): String = value.replace("%", "%25").replace("#", "%23")
    }
}

/** 두 DynamoDB 생성 경로가 같은 오류 분류를 쓰도록 한 곳에 둔다(원인 예외 없음, 오류 코드만). */
internal fun translateDynamoDbFailure(
    operationName: String,
    exception: SdkException,
    subject: String = "Journal idempotency",
): DataAccessException {
    val code = (exception as? AwsServiceException)?.awsErrorDetails()?.errorCode() ?: "SDK_CLIENT"
    val message = "$subject DynamoDB $operationName failed (code=$code)."
    return if (isDynamoDbThrottling(exception)) {
        TransientDataAccessResourceException(message)
    } else {
        DataAccessResourceFailureException(message)
    }
}

internal fun isDynamoDbThrottling(failure: Throwable): Boolean =
    failure is AwsServiceException &&
        (failure is ProvisionedThroughputExceededException ||
            failure.awsErrorDetails()?.errorCode() in THROTTLING_CODES ||
            failure.isThrottlingException)

private val THROTTLING_CODES = setOf("ThrottlingException", "ProvisionedThroughputExceededException", "RequestLimitExceeded")
