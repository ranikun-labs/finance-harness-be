package labs.ranikun.finance.journal.persistence

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.application.JournalNotFoundException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.slf4j.LoggerFactory
import org.springframework.dao.TransientDataAccessResourceException
import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.core.exception.ApiCallTimeoutException
import software.amazon.awssdk.core.exception.RetryableException
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.core.interceptor.Context
import software.amazon.awssdk.core.interceptor.ExecutionAttributes
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.CancellationReason
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import software.amazon.awssdk.services.dynamodb.model.TransactionConflictException
import software.amazon.awssdk.services.dynamodb.model.TransactionInProgressException
import java.net.SocketTimeoutException
import java.time.Clock
import java.time.Duration
import java.util.UUID

class DynamoDbJournalMetricsTests {

    private val registry = SimpleMeterRegistry()
    private val metrics = DynamoDbJournalMetrics(registry)

    @Test
    fun failuresAreClassifiedAndNormalConflictsAreNotErrors() {
        val throttling = AwsErrorDetails.builder().errorCode("ThrottlingException").build()
        val inProgressCode = AwsErrorDetails.builder().errorCode("TransactionInProgressException").build()
        val inProgress = TransactionInProgressException.builder().awsErrorDetails(inProgressCode).build() as TransactionInProgressException
        // SDK가 이 예외를 스로틀로 답하는 것이 순서를 정한 이유다.
        assertThat(inProgress.isThrottlingException).isTrue()
        val expected: List<Pair<Throwable, String>> = listOf(
            ConditionalCheckFailedException.builder().build() to "condition_failed",
            cancelled("None", "ConditionalCheckFailed") to "condition_failed",
            cancelled("ConditionalCheckFailed", "TransactionConflict") to "conflict",
            TransactionConflictException.builder().build() to "conflict",
            cancelled("None", "ThrottlingError") to "throttled",
            DynamoDbException.builder().awsErrorDetails(throttling).build() to "throttled",
            inProgress to "error",
            ApiCallTimeoutException.create(1) to "timeout",
            SdkClientException.create("socket", SocketTimeoutException()) to "timeout",
            cancelled("ValidationError") to "error",
            ResourceNotFoundException.builder().build() to "error",
            SdkClientException.create("connection refused") to "error",
        )

        assertThat(expected.map { DynamoDbJournalMetrics.outcomeOf(it.first) }).isEqualTo(expected.map { it.second })
    }

    /** 실제 SDK 호출로 최종 결과와 내부 재전송을 나눠 세는지, 식별자가 지표에 남지 않는지 확인한다. */
    @Test
    fun realCallsRecordOneFinalOutcomeAndSdkResendsSeparately() {
        val table = DynamoDbLocalFixture.newTableName()
        val faults = Faults()
        DynamoDbLocalFixture.newClientWith(metrics, faults).use { client ->
            faults.next = { throw RetryableException.create("response lost") }
            client.getItem(get(table))
            assertThat(calls("get_item", "success")).isEqualTo(1)
            assertThat(count("ranikun.dynamodb.request.retries", "get_item")).isEqualTo(1.0)

            client.putItem(put(table))
            assertThatThrownBy { client.putItem(put(table)) }.isInstanceOf(ConditionalCheckFailedException::class.java)
            assertThat(calls("put_item", "success")).isEqualTo(1)
            assertThat(calls("put_item", "condition_failed")).isEqualTo(1)

            faults.next = { Thread.sleep(2_000) }
            val impatient = get(table).toBuilder().overrideConfiguration { it.apiCallTimeout(Duration.ofMillis(300)) }.build()
            assertThatThrownBy { client.getItem(impatient) }.isInstanceOf(ApiCallTimeoutException::class.java)
            assertThat(calls("get_item", "timeout")).isEqualTo(1)

            assertThatThrownBy { client.getItem(get("missing-table")) }.isInstanceOf(ResourceNotFoundException::class.java)
            assertThat(calls("get_item", "error")).isEqualTo(1)

            // 목록에 없는 작업 이름은 태그 값을 늘리지 않는다.
            client.listTables()
            assertThat(calls("other", "success")).isEqualTo(1)
        }

        // le는 히스토그램 경계다.
        assertThat(registry.meters.flatMap { it.id.tags }.map { it.key }.toSet()).containsExactlyInAnyOrder("operation", "outcome", "le")
        assertThat(registry.meters.map { it.id.toString() }).noneMatch { SECRET in it || table in it || "missing-table" in it }
    }

    @Test
    fun conflictRetriesAndExhaustionAreCountedApart() {
        // 첫 건을 경보가 놓치지 않도록 0부터 보인다.
        assertThat(count("ranikun.dynamodb.conflict.exhausted", "edit")).isZero()

        var rounds = 0
        val settled = DynamoDbConflictRetry.untilSettled("Journal", "edit", metrics) { if (++rounds == 3) "done" else null }
        assertThat(settled).isEqualTo("done")
        assertThat(count("ranikun.dynamodb.conflict.retries", "edit")).isEqualTo(2.0)
        assertThat(count("ranikun.dynamodb.conflict.exhausted", "edit")).isZero()

        assertThatThrownBy { DynamoDbConflictRetry.untilSettled<String>("Journal", "append", metrics) { null } }
            .isInstanceOf(TransientDataAccessResourceException::class.java)
            .hasMessage("Journal DynamoDB append kept conflicting with other writes.")
        assertThat(count("ranikun.dynamodb.conflict.retries", "append")).isEqualTo(DynamoDbConflictRetry.MAX_ATTEMPTS - 1.0)
        assertThat(count("ranikun.dynamodb.conflict.exhausted", "append")).isEqualTo(1.0)
    }

    /** 지표 저장소가 고장 나도 재시도 결과와 정해진 예외가 그대로여야 한다. */
    @Test
    fun brokenRegistryNeverChangesTheResult() {
        val broken = DynamoDbJournalMetrics(
            object : SimpleMeterRegistry() {
                override fun newCounter(id: Meter.Id): Counter =
                    Mockito.mock(Counter::class.java) { throw IllegalStateException("registry is broken") }
            },
        )

        var rounds = 0
        assertThat(DynamoDbConflictRetry.untilSettled("Journal", "edit", broken) { if (++rounds == 2) "done" else null }).isEqualTo("done")
        assertThatThrownBy { DynamoDbConflictRetry.untilSettled<String>("Journal", "edit", broken) { null } }
            .isInstanceOf(TransientDataAccessResourceException::class.java)
        broken.batchExhausted(DynamoDbJournalMetrics.JOURNAL_LIST)
        broken.idempotencyOrphanFound()
    }

    @Test
    fun missingBodyBehindARecordLogsOnlyAFixedCode() {
        val adapter = DynamoDbJournalCreateUnitAdapter(
            DynamoDbLocalFixture.clientForTest(),
            JournalIdempotencyDynamoDbProperties(tableName = DynamoDbLocalFixture.newTableName(), region = "us-east-1"),
            object : JournalIdGenerator {
                override fun generate(): UUID = UUID.randomUUID()
            },
            Clock.systemUTC(),
            metrics,
        )
        val logger = LoggerFactory.getLogger(DynamoDbJournalCreateUnitAdapter::class.java) as Logger
        val logs = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(logs)
        try {
            assertThatThrownBy { adapter.requireActiveForReplay(IdentityUserId(SECRET), UUID.randomUUID()) }
                .isInstanceOf(JournalNotFoundException::class.java)
        } finally {
            logger.detachAppender(logs)
        }

        val event = logs.list.single()
        assertThat(event.level.toString()).isEqualTo("ERROR")
        assertThat(event.formattedMessage).isEqualTo("journal_idempotency_orphan")
        assertThat(event.throwableProxy).isNull()
        assertThat(registry.get("ranikun.journal.idempotency.orphans").counter().count()).isEqualTo(1.0)
    }

    private fun calls(operation: String, outcome: String): Long =
        registry.get("ranikun.dynamodb.request.duration").tags("operation", operation, "outcome", outcome).timer().count()

    private fun count(name: String, operation: String): Double = registry.get(name).tags("operation", operation).counter().count()

    private fun cancelled(vararg codes: String): Throwable = TransactionCanceledException.builder()
        .cancellationReasons(codes.map { CancellationReason.builder().code(it).build() }).build()

    private fun key() = listOf("pk", "sk").associateWith { AttributeValue.builder().s(SECRET).build() }

    private fun get(table: String): GetItemRequest = GetItemRequest.builder().tableName(table).key(key()).build()

    private fun put(table: String): PutItemRequest =
        PutItemRequest.builder().tableName(table).item(key()).conditionExpression("attribute_not_exists(pk)").build()

    /** 다음 응답 하나에만 [next]를 적용한다. */
    private class Faults : ExecutionInterceptor {
        @Volatile
        var next: (() -> Unit)? = null

        override fun afterTransmission(context: Context.AfterTransmission, executionAttributes: ExecutionAttributes) {
            val fault = next ?: return
            next = null
            fault()
        }
    }

    private companion object {
        const val SECRET = "user-secret-7f31"
    }
}
