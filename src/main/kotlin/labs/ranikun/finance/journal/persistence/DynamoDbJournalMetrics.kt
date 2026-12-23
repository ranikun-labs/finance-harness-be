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
import software.amazon.awssdk.services.dynamodb.model.TransactionInProgressException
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
 * - `ranikun.dynamodb.throttle.retries`: 스로틀로 취소된 쓰기나 못 읽은 본문 때문에 앱이 다시 시도한 횟수.
 * - `ranikun.dynamodb.throttle.results`: 스로틀을 만난 요청의 결과. 다시 시도해 성공했거나(`success`) 끝까지 막혀 포기했다(`exhausted`).
 * - `ranikun.dynamodb.batch.exhausted`: 호출은 성공했지만 못 읽은 키가 끝까지 남아 목록 요청이 실패한 건수.
 * - `ranikun.journal.idempotency.orphans`: 생성·회고의 멱등 기록이나 회고 목록 항목이 가리킨 본문이 없는 건수.
 *
 * 태그는 유한한 값만 쓴다. 사용자·저널 ID, 키, 테이블 이름, 예외 메시지는 태그에도 로그에도 남기지 않는다.
 */
class DynamoDbJournalMetrics(private val registry: MeterRegistry) : ExecutionInterceptor {

    private val timers = ConcurrentHashMap<Pair<String, String>, Timer>()

    // 드물게 오르는 값은 0부터 내보낸다. 처음 나타난 값은 Prometheus increase()가 증가로 보지 않아 첫 건을 놓친다.
    init {
        listOf("create", "append", RETROSPECTIVE_LIST).forEach { orphans(it) }
        listOf("create", "edit", "transition", "append").forEach { exhausted("conflict", it) }
        listOf(JOURNAL_LIST, RETROSPECTIVE_LIST).forEach { exhausted("batch", it) }
        listOf("create", "edit", "transition", "append", JOURNAL_LIST, RETROSPECTIVE_LIST).forEach {
            throttleRetries(it)
            throttleResults(it, "success")
            throttleResults(it, "exhausted")
        }
    }

    internal fun conflictRetried(operation: String) =
        safely { registry.counter("ranikun.dynamodb.conflict.retries", "operation", operation).increment() }

    internal fun conflictExhausted(operation: String) = safely { exhausted("conflict", operation).increment() }

    internal fun batchExhausted(operation: String) = safely { exhausted("batch", operation).increment() }

    internal fun throttleRetried(operation: String) = safely { throttleRetries(operation).increment() }

    internal fun throttleRecovered(operation: String) = safely { throttleResults(operation, "success").increment() }

    internal fun throttleExhausted(operation: String) = safely { throttleResults(operation, "exhausted").increment() }

    internal fun orphanFound(operation: String) = safely { orphans(operation).increment() }

    private fun orphans(operation: String): Counter = Counter.builder("ranikun.journal.idempotency.orphans")
        .description("Stored references whose body item is missing")
        .tag("operation", operation)
        .register(registry)

    private fun throttleRetries(operation: String): Counter =
        registry.counter("ranikun.dynamodb.throttle.retries", "operation", operation)

    private fun throttleResults(operation: String, outcome: String): Counter =
        registry.counter("ranikun.dynamodb.throttle.results", "operation", operation, "outcome", outcome)

    private fun exhausted(kind: String, operation: String): Counter =
        registry.counter("ranikun.dynamodb.$kind.exhausted", "operation", operation)

    /** 이미 저장된 쓰기나 정해진 오류 응답이 지표 기록 때문에 바뀌면 안 된다. */
    private inline fun safely(record: () -> Unit) {
        runCatching(record)
    }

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
        safely {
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

        internal const val JOURNAL_LIST = "journal_list"
        internal const val RETROSPECTIVE_LIST = "retrospective_list"

        /** 조건 실패와 충돌은 호출 하나만으로 실패가 아니라서 오류(error)와 나눈다. */
        internal fun outcomeOf(failure: Throwable): String = when {
            failure is ConditionalCheckFailedException -> "condition_failed"
            failure is TransactionConflictException -> "conflict"
            failure is TransactionCanceledException -> cancellationOutcome(failure.cancellationReasons().map(CancellationReason::code))
            // SDK는 처리 중인 트랜잭션도 스로틀로 답한다. 결과를 모르는 상태라 용량 부족과 섞지 않는다.
            failure is TransactionInProgressException -> "error"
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
