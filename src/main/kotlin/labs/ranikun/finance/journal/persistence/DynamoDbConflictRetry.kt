package labs.ranikun.finance.journal.persistence

import java.util.concurrent.ThreadLocalRandom

/** 저널 DynamoDB 쓰기가 다른 쓰기에 졌을 때 다시 판정하는 횟수와 간격. 저널 변경과 회고가 같은 값을 쓴다. */
internal object DynamoDbConflictRetry {

    /** 처음 시도를 포함한 횟수. 마지막까지 지면 아무것도 쓰지 않고 일시 실패로 끝난다. */
    const val MAX_ATTEMPTS = 8
    private const val BASE_MILLIS = 20L

    /** 같은 저널에 몰린 요청이 같은 박자로 다시 부딪히지 않게 무작위 시간을 더한다. 마지막 시도 뒤에는 쉬지 않는다. */
    fun pauseAfter(round: Int) {
        if (round >= MAX_ATTEMPTS) return
        val base = BASE_MILLIS * round
        Thread.sleep(base + ThreadLocalRandom.current().nextLong(base))
    }
}
