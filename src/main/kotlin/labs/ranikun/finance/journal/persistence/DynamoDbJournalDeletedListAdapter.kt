package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalDeletedListPort
import labs.ranikun.finance.journal.application.JournalDeletedRecord
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Component
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.QueryRequest
import java.time.Instant
import java.util.UUID

/**
 * [JournalDeletedListPort]의 DynamoDB 구현. [DynamoDbJournalMutationUnitAdapter]와 같은 스위치로만 켜지고, 조합 검사도 그쪽이 한다.
 *
 * 소유자 파티션의 `DEL#<삭제 시각 고정폭>#<journalId>` 항목을 ConsistentRead Query(역순)로 읽는다. GSI와 Scan은 쓰지 않는다.
 * 고정폭 시각과 소문자 16진 ID라서 문자열 역순이 "삭제 시각 내림차순, ID 부호 없는 바이트 내림차순"과 같다.
 *
 * 응답 필드를 항목에 모두 담아 본문을 읽지 않는다. 삭제된 저널은 복구 전까지 바뀌지 않고, 복구는 이 항목을 같은 트랜잭션에서 지우므로
 * 항목의 리비전은 본문과 어긋나지 않는다.
 */
@Component
@Primary
@ConditionalOnProperty(prefix = JOURNAL_MUTATION_DYNAMODB_PREFIX, name = [JOURNAL_MUTATION_DYNAMODB_ENABLED], havingValue = "true")
class DynamoDbJournalDeletedListAdapter(
    private val client: DynamoDbClient,
    private val properties: JournalIdempotencyDynamoDbProperties,
) : JournalDeletedListPort {

    override fun findDeleted(owner: IdentityUserId, limitPlusOne: Int): List<JournalDeletedRecord> {
        val result = ArrayList<JournalDeletedRecord>()
        var startKey: Map<String, AttributeValue>? = null
        while (result.size < limitPlusOne) {
            val request = QueryRequest.builder()
                .tableName(properties.tableName)
                .consistentRead(true)
                .scanIndexForward(false)
                .limit(limitPlusOne - result.size)
                .keyConditionExpression("pk = :pk AND begins_with(sk, :del)")
                .expressionAttributeValues(
                    mapOf(
                        ":pk" to s(DynamoDbJournalIdempotencyRepositoryAdapter.partitionKey(owner.value)),
                        ":del" to s(DEL_PREFIX),
                    ),
                )
            startKey?.let { request.exclusiveStartKey(it) }
            val page = try {
                client.query(request.build())
            } catch (exception: SdkException) {
                throw translateDynamoDbFailure("list", exception, "Journal deleted list")
            }
            page.items().forEach { result.add(toRecord(it)) }
            // 한 페이지가 요청 수보다 일찍 잘릴 수 있으므로 LastEvaluatedKey가 없을 때만 끝이다.
            startKey = page.lastEvaluatedKey().takeUnless { it.isNullOrEmpty() } ?: break
        }
        return result
    }

    private fun toRecord(item: Map<String, AttributeValue>): JournalDeletedRecord = JournalDeletedRecord(
        journalId = UUID.fromString(str(item, DynamoDbJournalCreateUnitAdapter.ATTR_JOURNAL_ID)),
        type = str(item, DynamoDbJournalCreateUnitAdapter.ATTR_TYPE),
        revision = item[DynamoDbJournalCreateUnitAdapter.ATTR_REVISION]?.n()?.toLong()
            ?: throw IllegalStateException("Journal deleted list item is missing revision."),
        deletedAt = Instant.parse(str(item, DynamoDbJournalCreateUnitAdapter.ATTR_DELETED_AT)),
    )

    private fun str(item: Map<String, AttributeValue>, name: String): String =
        item[name]?.s() ?: throw IllegalStateException("Journal deleted list item is missing $name.")

    companion object {
        private const val DEL_PREFIX = "DEL#"

        internal fun key(owner: IdentityUserId, deletedAt: Instant, journalId: UUID): Map<String, AttributeValue> = mapOf(
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_PK to
                s(DynamoDbJournalIdempotencyRepositoryAdapter.partitionKey(owner.value)),
            DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_SK to
                s(DEL_PREFIX + JournalTimeKey.ofInstant(deletedAt) + "#" + journalId),
        )

        internal fun item(
            owner: IdentityUserId,
            journalId: UUID,
            type: String,
            revision: Long,
            deletedAt: Instant,
        ): Map<String, AttributeValue> = key(owner, deletedAt, journalId) + mapOf(
            DynamoDbJournalCreateUnitAdapter.ATTR_JOURNAL_ID to s(journalId.toString()),
            DynamoDbJournalCreateUnitAdapter.ATTR_TYPE to s(type),
            DynamoDbJournalCreateUnitAdapter.ATTR_REVISION to AttributeValue.builder().n(revision.toString()).build(),
            DynamoDbJournalCreateUnitAdapter.ATTR_DELETED_AT to
                s(DynamoDbJournalIdempotencyRepositoryAdapter.CREATED_AT_FORMAT.format(deletedAt)),
        )

        private fun s(value: String): AttributeValue = AttributeValue.builder().s(value).build()
    }
}
