package labs.ranikun.finance.journal.persistence

import org.springframework.dao.TransientDataAccessResourceException
import java.util.concurrent.ThreadLocalRandom

/** 스로틀 때문에 트랜잭션이 취소됐다. 아무것도 쓰이지 않은 것이 확실하므로 처음부터 다시 판정해도 된다. */
internal class DynamoDbTransactionThrottledException(message: String) : TransientDataAccessResourceException(message)

/**
 * 요청 하나가 스로틀 때문에 기다리는 시간을 관리한다. 요청마다 새로 만든다.
 *
 * SDK는 호출 전체가 거부되면 스스로 다시 보내지만, 스로틀로 취소된 트랜잭션과 BatchGetItem의 UnprocessedKeys는
 * 다시 보내지 않는다. 이 둘만 다룬다. 초당 상한이 풀리도록 합계 1초 넘게 기다리되 [MAX_TOTAL_MILLIS]를 넘지 않는다.
 */
internal class DynamoDbThrottleRetry(
    private val operationName: String,
    private val metrics: DynamoDbJournalMetrics,
    private val sleep: (Long) -> Unit = Thread::sleep,
) {

    private var waited = 0L

    /** [attempt]번째 재시도 전에 기다린다. 전체 한도를 넘게 되면 기다리지 않고 false를 돌려준다. */
    fun pause(attempt: Int): Boolean {
        val millis = BASE_MILLIS * attempt + ThreadLocalRandom.current().nextLong(JITTER_MILLIS)
        if (waited + millis > MAX_TOTAL_MILLIS) return false
        waited += millis
        metrics.throttleRetried(operationName)
        sleep(millis)
        return true
    }

    /**
     * 요청 전체를 감싸 스로틀을 만난 요청의 결과를 한 번만 센다. 스로틀 뒤에 다른 이유로 실패하면 어느 쪽으로도 세지 않는다.
     * 못 읽은 본문 때문에 포기하는 쪽은 [gaveUp]을 직접 부른다.
     */
    inline fun <T> observe(call: () -> T): T {
        val result = try {
            call()
        } catch (exception: DynamoDbTransactionThrottledException) {
            gaveUp()
            throw exception
        }
        if (waited > 0) metrics.throttleRecovered(operationName)
        return result
    }

    fun gaveUp() = metrics.throttleExhausted(operationName)

    /** [call]은 저장 상태를 다시 읽는 것부터 시작해야 한다. 기다리는 사이 다른 요청이 같은 저널을 바꿨을 수 있다. */
    inline fun <T> run(call: () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return call()
            } catch (exception: DynamoDbTransactionThrottledException) {
                attempt++
                if (attempt > MAX_RETRIES || !pause(attempt)) throw exception
            }
        }
    }

    companion object {
        const val MAX_RETRIES = 3
        const val MAX_TOTAL_MILLIS = 2_000L
        private const val BASE_MILLIS = 200L
        private const val JITTER_MILLIS = 100L
    }
}
