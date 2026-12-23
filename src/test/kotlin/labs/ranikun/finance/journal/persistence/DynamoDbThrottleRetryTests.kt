package labs.ranikun.finance.journal.persistence

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class DynamoDbThrottleRetryTests {

    private val waits = ArrayList<Long>()
    private val retry = DynamoDbThrottleRetry { waits += it }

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
    fun otherFailuresAreNotRetried() {
        var calls = 0
        assertThatThrownBy { retry.run<Unit> { calls++; error("other") } }.isInstanceOf(IllegalStateException::class.java)
        assertThat(calls).isEqualTo(1)
        assertThat(waits).isEmpty()
    }
}
