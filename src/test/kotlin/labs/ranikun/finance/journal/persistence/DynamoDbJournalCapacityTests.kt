package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalCreateCommand
import labs.ranikun.finance.journal.application.JournalCreateUnitRequest
import labs.ranikun.finance.journal.application.JournalCreateUnitResult
import labs.ranikun.finance.journal.application.JournalCursor
import labs.ranikun.finance.journal.application.JournalEditChange
import labs.ranikun.finance.journal.application.JournalEditContent
import labs.ranikun.finance.journal.application.JournalEditUnitRequest
import labs.ranikun.finance.journal.application.JournalEditUnitResult
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.application.JournalLifecycleTarget
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendRequest
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendResult
import labs.ranikun.finance.journal.application.JournalTransitionUnitRequest
import labs.ranikun.finance.journal.application.JournalTransitionUnitResult
import labs.ranikun.finance.journal.application.ResolvedJournalTime
import labs.ranikun.finance.journal.application.RetrospectiveContent
import labs.ranikun.finance.journal.domain.JournalConstraints
import labs.ranikun.finance.journal.domain.JournalType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import software.amazon.awssdk.core.SdkRequest
import software.amazon.awssdk.core.interceptor.Context
import software.amazon.awssdk.core.interceptor.ExecutionAttributes
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse
import software.amazon.awssdk.services.dynamodb.model.ConsumedCapacity
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import software.amazon.awssdk.services.dynamodb.model.QueryRequest
import software.amazon.awssdk.services.dynamodb.model.QueryResponse
import software.amazon.awssdk.services.dynamodb.model.ReturnConsumedCapacity
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import kotlin.math.ceil

/**
 * 요청 하나가 쓰는 DynamoDB 단위를 어댑터가 실제로 보낸 요청에서 구한다.
 * docs/dynamodb-table-requirements.md의 처리량 표가 이 값을 쓴다. 초당 상한보다 큰 요청이 어느 것인지 여기서 고정한다.
 *
 * - 읽기: DynamoDB Local이 돌려준 소비 용량이다.
 * - 쓰기: 저장된 항목 크기에 AWS 규칙(트랜잭션은 항목마다 1KB당 2단위, 올림)을 적용해 계산한다.
 *   DynamoDB Local 2.5.2는 트랜잭션의 항목 크기를 모두 더한 뒤 올림하고 1KB당 4단위로 답해 규칙과 다르다.
 *
 * DynamoDB Local은 상한이나 스로틀을 재현하지 않는다. 실제 테이블의 측정을 대신하지 않는다.
 */
class DynamoDbJournalCapacityTests {

    private val meter = CapacityMeter()
    private val client: DynamoDbClient = DynamoDbLocalFixture.newClientWith(meter)
    private val owner = IdentityUserId("0190e8f0-8a00-7000-8000-0000000000aa")
    private val start = Instant.parse("2026-08-01T00:00:00Z")
    private lateinit var properties: JournalIdempotencyDynamoDbProperties

    @BeforeEach
    fun newTable() {
        properties = JournalIdempotencyDynamoDbProperties(tableName = DynamoDbLocalFixture.newTableName(), region = "us-east-1")
    }

    @AfterEach
    fun closeClient() = client.close()

    @Test
    fun onlyTheLargestRetrospectiveAppendExceedsTheWriteCapInOneRequest() {
        val id = UUID.randomUUID()
        val mutations = DynamoDbJournalMutationUnitAdapter(client, properties, Clock.systemUTC())

        assertThat(measure { create(id, 0, MAX_KEY_CONTENT, MAX_QUESTIONS) }.write).isEqualTo(70.0)

        val edited = measure {
            val content = JournalEditContent.Study(MAX_TITLE, MAX_KEY_CONTENT, MAX_QUESTIONS)
            val change = object : JournalEditChange {
                override fun expectedRevision() = 0L
                override fun contentFor(type: JournalType) = content
            }
            assertThat(mutations.edit(JournalEditUnitRequest(owner, id, change))).isEqualTo(JournalEditUnitResult.Applied(1))
        }
        assertThat(edited.write).isEqualTo(66.0)

        for ((revision, target) in listOf(1L to JournalLifecycleTarget.DELETED, 2L to JournalLifecycleTarget.ACTIVE)) {
            val moved = measure {
                val result = mutations.transition(JournalTransitionUnitRequest(owner, id, revision, target))
                assertThat(result).isEqualTo(JournalTransitionUnitResult.Applied(revision + 1))
            }
            // 삭제된 본문은 deletedAt만큼 커져 34KB로 올림된다.
            assertThat(moved.write).describedAs(target.name).isEqualTo(72.0)
        }

        val small = measure { append(id, 3, RetrospectiveContent(3, "돌아봄", null, null, null)) }
        assertThat(small.write).isEqualTo(72.0)
        val largest = measure { append(id, 3, MAX_RETROSPECTIVE) }
        assertThat(largest.write).isEqualTo(130.0).isGreaterThan(WRITE_CAP)
    }

    /** 다음 쪽은 색인 구간에 커서 항목이 들어 있어도 첫 쪽보다 더 읽지 않는다. */
    @ParameterizedTest
    @CsvSource("4, 7, 25, 105", "10, 13, 67, 307", "33, 31, 193, 913")
    fun listReadsTheSameUnitsOnEveryPage(itemKb: Int, homePage: Double, defaultPage: Double, largestPage: Double) {
        val (keyContent, questions) = when (itemKb) {
            4 -> "가".repeat(1_100) to emptyList()
            10 -> "가".repeat(3_200) to emptyList()
            else -> MAX_KEY_CONTENT to MAX_QUESTIONS
        }
        repeat(230) { create(UUID.randomUUID(), it, keyContent, questions) }

        for ((limit, expected) in listOf(2 to homePage, 20 to defaultPage, 100 to largestPage)) {
            var cursor: JournalCursor? = null
            repeat(2) { page ->
                val read = measure { cursor = page(cursor, limit) }
                assertThat(read.read).describedAs("limit=%d page=%d", limit, page + 1).isEqualTo(expected)
            }
        }
        assertThat(largestPage).isGreaterThan(READ_CAP)
    }

    @Test
    fun aFullPageOfLargestRetrospectivesExceedsTheReadCap() {
        val id = UUID.randomUUID()
        create(id, 0, "핵심", emptyList())
        repeat(RETROSPECTIVE_PAGE_PLUS_ONE) { append(id, 0, MAX_RETROSPECTIVE) }

        val read = measure { assertThat(retrospectives().list(owner, id, RETROSPECTIVE_PAGE_PLUS_ONE)).hasSize(RETROSPECTIVE_PAGE_PLUS_ONE) }

        assertThat(read.read).isEqualTo(412.0).isGreaterThan(READ_CAP)
    }

    private fun page(cursor: JournalCursor?, limit: Int): JournalCursor {
        val rows = DynamoDbJournalReadStore(client, properties, maxUnprocessedRetries = 3).findList(owner, cursor, limit + 1, null)
        assertThat(rows).hasSize(limit + 1)
        return rows[limit - 1].let { JournalCursor(version = 1, type = null, occurredAtUtc = it.occurredAtUtc, journalId = it.journalId) }
    }

    private fun create(id: UUID, minute: Int, keyContent: String, questions: List<String>) {
        val occurredAt = start.plusSeconds(60L * minute)
        val ids = object : JournalIdGenerator {
            override fun generate(): UUID = id
        }
        val time = ResolvedJournalTime(occurredAt, LocalDateTime.ofInstant(occurredAt, ZoneId.of("Asia/Seoul")), "Asia/Seoul")
        val command = JournalCreateCommand.Study(MAX_TITLE, keyContent, questions, time)
        val result = DynamoDbJournalCreateUnitAdapter(client, properties, ids, Clock.systemUTC())
            .create(JournalCreateUnitRequest(owner, "key-$id", "v1:sha256:" + "f".repeat(64), command))
        assertThat(result).isInstanceOf(JournalCreateUnitResult.Created::class.java)
    }

    private fun append(id: UUID, revision: Long, content: RetrospectiveContent) {
        val request = JournalRetrospectiveAppendRequest(
            owner, id, UUID.randomUUID(), UUID.randomUUID().toString(), content.copy(sourceRevision = revision),
        )
        assertThat(retrospectives().append(request)).isInstanceOf(JournalRetrospectiveAppendResult.Appended::class.java)
    }

    private fun retrospectives() = DynamoDbJournalRetrospectiveAdapter(client, properties, Clock.systemUTC())

    private fun measure(call: () -> Unit): Units {
        meter.reset()
        call()
        return Units(meter.read, meter.write)
    }

    private data class Units(val read: Double, val write: Double)

    /** 읽기는 소비 용량 응답을 켜서 더하고, 쓰기는 트랜잭션 전후의 저장된 항목으로 계산한다. 어댑터 코드는 바꾸지 않는다. */
    private class CapacityMeter : ExecutionInterceptor {
        var read = 0.0
            private set
        var write = 0.0
            private set
        private var before: List<Int> = emptyList()

        fun reset() {
            read = 0.0
            write = 0.0
        }

        override fun modifyRequest(context: Context.ModifyRequest, attributes: ExecutionAttributes): SdkRequest {
            val total = ReturnConsumedCapacity.TOTAL
            return when (val request = context.request()) {
                is GetItemRequest -> request.toBuilder().returnConsumedCapacity(total).build()
                is BatchGetItemRequest -> request.toBuilder().returnConsumedCapacity(total).build()
                is QueryRequest -> request.toBuilder().returnConsumedCapacity(total).build()
                is TransactWriteItemsRequest -> request.also { before = storedSizes(it) }
                else -> error("Unmeasured DynamoDB request: ${request::class.simpleName}")
            }
        }

        override fun afterExecution(context: Context.AfterExecution, attributes: ExecutionAttributes) {
            when (val response = context.response()) {
                is GetItemResponse -> read += units(response.consumedCapacity())
                is BatchGetItemResponse -> response.consumedCapacity().forEach { read += units(it) }
                is QueryResponse -> read += units(response.consumedCapacity())
                is TransactWriteItemsResponse -> {
                    val after = storedSizes(context.request() as TransactWriteItemsRequest)
                    // 바꾸기 전과 후 중 큰 쪽으로 센다. 조건 확인도 확인한 항목의 크기만큼 든다.
                    write += before.zip(after) { old, new -> 2.0 * ceil(maxOf(old, new, 1) / 1024.0) }.sum()
                }
            }
        }

        private fun units(capacity: ConsumedCapacity): Double = checkNotNull(capacity.capacityUnits()) { "capacity was not returned" }

        private fun storedSizes(request: TransactWriteItemsRequest): List<Int> = request.transactItems().map { action ->
            val (table, key) = action.put()?.let { it.tableName() to it.item() }
                ?: action.update()?.let { it.tableName() to it.key() }
                ?: action.delete()?.let { it.tableName() to it.key() }
                ?: action.conditionCheck().let { it.tableName() to it.key() }
            DynamoDbLocalFixture.rawItem(table, key.getValue("pk").s(), key.getValue("sk").s())
                .entries.sumOf { (name, value) -> name.toByteArray().size + size(value) }
        }

        /** AWS 문서의 항목 크기 규칙. 어댑터가 쓰는 문자열·숫자·목록만 다룬다. */
        private fun size(value: AttributeValue): Int = when {
            value.s() != null -> value.s().toByteArray().size
            value.n() != null -> (value.n().length + 1) / 2 + 1
            value.hasL() -> 3 + value.l().sumOf { size(it) + 1 }
            else -> error("Unmeasured attribute type")
        }
    }

    private companion object {
        /** 문서에 적힌 DEV 초당 상한. */
        const val READ_CAP = 100.0
        const val WRITE_CAP = 100.0
        const val RETROSPECTIVE_PAGE_PLUS_ONE = 51

        /** API가 받는 가장 긴 글. 한글은 UTF-8로 3바이트다. */
        val MAX_TITLE = "가".repeat(JournalConstraints.TITLE_MAX_LENGTH)
        val MAX_KEY_CONTENT = "가".repeat(JournalConstraints.KEY_CONTENT_MAX_LENGTH)
        val MAX_QUESTIONS = List(JournalConstraints.OPEN_QUESTIONS_MAX_COUNT) { "가".repeat(JournalConstraints.OPEN_QUESTION_MAX_LENGTH) }
        val MAX_RETROSPECTIVE = "가".repeat(2_000).let { RetrospectiveContent(0, "가".repeat(4_000), it, it, it) }
    }
}
