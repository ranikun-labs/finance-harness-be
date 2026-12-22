package labs.ranikun.finance.journal.persistence

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.composite.CompositeMeterRegistry
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException
import software.amazon.awssdk.core.exception.ApiCallTimeoutException
import software.amazon.awssdk.core.interceptor.Context
import software.amazon.awssdk.core.interceptor.ExecutionAttribute
import software.amazon.awssdk.core.interceptor.ExecutionAttributes
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor
import software.amazon.awssdk.core.interceptor.SdkExecutionAttribute
import software.amazon.awssdk.services.dynamodb.model.CancellationReason
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import software.amazon.awssdk.services.dynamodb.model.TransactionConflictException
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 저널 DynamoDB 지표. SDK 클라이언트에 인터셉터로 한 번만 붙으므로 어댑터는 호출마다 기록하지 않는다.
 *
 * - `ranikun.dynamodb.request.duration`: 호출 하나의 최종 결과와 걸린 시간. SDK 내부 재시도와 그 대기를 포함한다.
 * - `ranikun.dynamodb.request.retries`: SDK가 같은 호출을 다시 보낸 횟수. 나중에 성공한 호출의 재전송도 센다.
 * - `ranikun.dynamodb.conflict.retries`·`.exhausted`: 앱이 다른 쓰기에 져서 다시 판정한 횟수와, 끝까지 져서 포기한 건수.
 * - `ranikun.journal.idempotency.orphans`: 생성 멱등 기록이 가리킨 본문이 없는 건수.
 *
 * 태그는 유한한 값만 쓴다. 사용자·저널 ID, 키, 테이블 이름, 예외 메시지는 태그에도 로그에도 남기지 않는다.
 */
class DynamoDbJournalMetrics(private val registry: MeterRegistry) : ExecutionInterceptor {

    private val timers = ConcurrentHashMap<Pair<String, String>, Timer>()

    // 드물게 오르는 값은 0부터 내보낸다. 처음 나타난 값은 Prometheus increase()가 증가로 보지 않아 첫 건을 놓친다.
    private val orphans = Counter.builder("ranikun.journal.idempotency.orphans")
        .description("Create idempotency records whose journal body is missing")
        .register(registry)

    init {
        CONFLICT_OPERATIONS.forEach { exhausted(it) }
    }

    internal fun conflictRetried(operation: String) =
        registry.counter("ranikun.dynamodb.conflict.retries", "operation", operation).increment()

    internal fun conflictExhausted(operation: String) = exhausted(operation).increment()

    internal fun idempotencyOrphanFound() = orphans.increment()

    private fun exhausted(operation: String): Counter =
        registry.counter("ranikun.dynamodb.conflict.exhausted", "operation", operation)

    override fun beforeExecution(context: Context.BeforeExecution, executionAttributes: ExecutionAttributes) {
        executionAttributes.putAttribute(CALL, Call())
    }

    /** 전송마다 불린다. 첫 전송 뒤의 것이 SDK 내부 재시도다. */
    override fun beforeTransmission(context: Context.BeforeTransmission, executionAttributes: ExecutionAttributes) {
        executionAttributes.getAttribute(CALL)?.let { it.sent++ }
    }

    override fun afterExecution(context: Context.AfterExecution, executionAttributes: ExecutionAttributes) =
        record("success", executionAttributes)

    override fun onExecutionFailure(context: Context.FailedExecution, executionAttributes: ExecutionAttributes) =
        record(outcomeOf(context.exception()), executionAttributes)

    private fun record(outcome: String, attributes: ExecutionAttributes) {
        val call = attributes.getAttribute(CALL) ?: return
        val operation = OPERATIONS[attributes.getAttribute(SdkExecutionAttribute.OPERATION_NAME)] ?: "other"
        // 이미 저장된 쓰기가 지표 기록 때문에 실패로 바뀌면 안 된다.
        runCatching {
            timers.computeIfAbsent(operation to outcome) {
                Timer.builder("ranikun.dynamodb.request.duration")
                    .description("DynamoDB call time by final outcome, including SDK retries")
                    .tag("operation", operation)
                    .tag("outcome", outcome)
                    .serviceLevelObjectives(*HISTOGRAM_BUCKETS)
                    .register(registry)
            }.record(System.nanoTime() - call.startedAt, TimeUnit.NANOSECONDS)
            if (call.sent > 1) {
                registry.counter("ranikun.dynamodb.request.retries", "operation", operation).increment(call.sent - 1.0)
            }
        }
    }

    private class Call {
        val startedAt: Long = System.nanoTime()

        @Volatile
        var sent = 0
    }

    companion object {
        /** 지표를 붙이지 않은 어댑터용. 아무 데도 기록하지 않는다. */
        internal fun none() = DynamoDbJournalMetrics(CompositeMeterRegistry())

        /** 조건 실패와 충돌은 정상 업무 흐름이라 오류(error)와 나눈다. */
        internal fun outcomeOf(failure: Throwable): String = when {
            failure is ConditionalCheckFailedException -> "condition_failed"
            failure is TransactionConflictException -> "conflict"
            failure is TransactionCanceledException -> cancellationOutcome(failure.cancellationReasons().map(CancellationReason::code))
            isDynamoDbThrottling(failure) -> "throttled"
            generateSequence(failure) { it.cause }.take(MAX_CAUSE_DEPTH).any(::isTimeout) -> "timeout"
            else -> "error"
        }

        private fun cancellationOutcome(reasons: List<String?>): String = when {
            DynamoDbJournalCreateUnitAdapter.TRANSACTION_CONFLICT in reasons -> "conflict"
            DynamoDbJournalCreateUnitAdapter.CONDITIONAL_CHECK_FAILED in reasons -> "condition_failed"
            reasons.any { it in DynamoDbJournalCreateUnitAdapter.THROTTLING_REASONS } -> "throttled"
            else -> "error"
        }

        private fun isTimeout(error: Throwable): Boolean =
            error is ApiCallTimeoutException || error is ApiCallAttemptTimeoutException || error is SocketTimeoutException

        private const val MAX_CAUSE_DEPTH = 16
        private val CALL = ExecutionAttribute<Call>("labs.ranikun.finance.dynamodb.call")
        private val CONFLICT_OPERATIONS = listOf("edit", "transition", "append")
        private val OPERATIONS = mapOf(
            "GetItem" to "get_item",
            "BatchGetItem" to "batch_get_item",
            "Query" to "query",
            "PutItem" to "put_item",
            "TransactWriteItems" to "transact_write_items",
        )

        /** JDBC 지표(`ranikun.db.query.duration`)와 같은 경계다. */
        private val HISTOGRAM_BUCKETS =
            listOf<Long>(1, 5, 10, 25, 50, 100, 250, 500, 1_000, 2_500, 5_000, 10_000, 15_000, 30_000)
                .map(Duration::ofMillis).toTypedArray()
    }
}
