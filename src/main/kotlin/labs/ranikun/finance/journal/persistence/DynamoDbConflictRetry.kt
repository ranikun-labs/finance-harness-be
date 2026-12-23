package labs.ranikun.finance.journal.persistence

import org.springframework.dao.TransientDataAccessResourceException
import java.util.concurrent.ThreadLocalRandom

/** 저널 DynamoDB 쓰기가 다른 쓰기에 졌을 때 다시 판정하는 횟수와 간격. 저널 변경과 회고가 같은 값을 쓴다. */
internal object DynamoDbConflictRetry {

    /** 처음 시도를 포함한 횟수. 마지막까지 지면 아무것도 쓰지 않고 일시 실패로 끝난다. */
    const val MAX_ATTEMPTS = 8
    private const val BASE_MILLIS = 20L

    /** [attempt]가 null이면 다른 쓰기에 졌다는 뜻이다. 다시 읽어 판정하고, 계속 지면 일시 실패로 끝낸다. 스로틀은 따로 센다. */
    inline fun <T : Any> untilSettled(
        subject: String,
        operationName: String,
        metrics: DynamoDbJournalMetrics,
        attempt: () -> T?,
    ): T {
        val throttle = DynamoDbThrottleRetry(operationName, metrics)
        return throttle.observe {
            for (round in 1..MAX_ATTEMPTS) {
                throttle.run(attempt)?.let { return@observe it }
                if (round < MAX_ATTEMPTS) metrics.conflictRetried(operationName)
                pauseAfter(round)
            }
            metrics.conflictExhausted(operationName)
            throw TransientDataAccessResourceException("$subject DynamoDB $operationName kept conflicting with other writes.")
        }
    }

    /** 같은 저널에 몰린 요청이 같은 박자로 다시 부딪히지 않게 무작위 시간을 더한다. 마지막 시도 뒤에는 쉬지 않는다. */
    fun pauseAfter(round: Int) {
        if (round >= MAX_ATTEMPTS) return
        val base = BASE_MILLIS * round
        Thread.sleep(base + ThreadLocalRandom.current().nextLong(base))
    }
}
