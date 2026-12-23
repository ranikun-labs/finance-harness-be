package labs.ranikun.finance.journal.persistence

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class DynamoDbThrottleRetryTests {

    private val registry = SimpleMeterRegistry()
    private val metrics = DynamoDbJournalMetrics(registry)
    private val waits = ArrayList<Long>()
    private val retry = DynamoDbThrottleRetry("edit", metrics) { waits += it }

    @Test
    fun waitsLongerThanOneSecondButNeverMoreThanTheTotalLimit() {
        var calls = 0
        assertThatThrownBy { retry.run<Unit> { calls++; throw DynamoDbTransactionThrottledException("throttled") } }
            .isInstanceOf(DynamoDbTransactionThrottledException::class.java)
        assertThat(calls).isEqualTo(1 + DynamoDbThrottleRetry.MAX_RETRIES)
        assertThat(waits.sum()).isBetween(1_000L, DynamoDbThrottleRetry.MAX_TOTAL_MILLIS)

        // 같은 요청의 뒤이은 재시도는 남은 한도만 쓴다.
        repeat(20) { retry.pause(1) }
        assertThat(waits.sum()).isLessThanOrEqualTo(DynamoDbThrottleRetry.MAX_TOTAL_MILLIS)
    }

    @Test
    fun retriesAndOneFinalResultAreCountedPerOperation() {
        // 첫 건을 경보가 놓치지 않도록 0부터 보인다.
        for (operation in listOf("create", "edit", "transition", "append", "journal_list", "retrospective_list")) {
            assertThat(registry.throttleCounts(operation)).describedAs(operation).containsExactly(0.0, 0.0, 0.0)
        }

        assertThat(retry.observe { retry.run { "untouched" } }).isEqualTo("untouched")
        assertThat(registry.throttleCounts("edit")).containsExactly(0.0, 0.0, 0.0)

        var calls = 0
        retry.observe { retry.run { if (++calls < 3) throw DynamoDbTransactionThrottledException("throttled") } }
        assertThat(registry.throttleCounts("edit")).containsExactly(2.0, 1.0, 0.0)

        val blocked = DynamoDbThrottleRetry("edit", metrics) { }
        assertThatThrownBy { blocked.observe { blocked.run<Unit> { throw DynamoDbTransactionThrottledException("throttled") } } }
            .isInstanceOf(DynamoDbTransactionThrottledException::class.java)
        assertThat(registry.throttleCounts("edit")).containsExactly(5.0, 1.0, 1.0)
        assertThat(registry.throttleCounts("create")).containsExactly(0.0, 0.0, 0.0)
        assertThat(registry.meters.filter { "throttle" in it.id.name }.flatMap { it.id.tags }.map { it.key }.toSet())
            .containsExactlyInAnyOrder("operation", "outcome")
    }

    @Test
    fun otherFailuresAreNotRetried() {
        var calls = 0
        assertThatThrownBy { retry.run<Unit> { calls++; error("other") } }.isInstanceOf(IllegalStateException::class.java)
        assertThat(calls).isEqualTo(1)
        assertThat(waits).isEmpty()
    }
}

/** 스로틀 지표를 (재시도, 성공, 포기) 순서로 읽는다. */
internal fun MeterRegistry.throttleCounts(operation: String): List<Double> = listOf(
    get("ranikun.dynamodb.throttle.retries").tags("operation", operation).counter().count(),
    get("ranikun.dynamodb.throttle.results").tags("operation", operation, "outcome", "success").counter().count(),
    get("ranikun.dynamodb.throttle.results").tags("operation", operation, "outcome", "exhausted").counter().count(),
)
