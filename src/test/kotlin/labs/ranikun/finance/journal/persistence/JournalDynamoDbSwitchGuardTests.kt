package labs.ranikun.finance.journal.persistence

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner

/** 저널 DynamoDB 스위치는 모두 켜거나 모두 꺼야만 기동된다. 모든 조합(2^5)을 확인한다. */
class JournalDynamoDbSwitchGuardTests {

    private val runner = ApplicationContextRunner().withUserConfiguration(JournalDynamoDbSwitchGuard::class.java)

    private val switches = listOf(
        "finance.journal.idempotency.store=dynamodb",
        "finance.journal.create-unit.dynamodb.enabled=true",
        "finance.journal.read-store.dynamodb.enabled=true",
        "finance.journal.mutation.dynamodb.enabled=true",
        "finance.journal.retrospective.dynamodb.enabled=true",
    )

    @Test
    fun onlyAllOffAndAllOnStart() {
        for (mask in 0 until (1 shl switches.size)) {
            val (on, off) = switches.withIndex().partition { mask shr it.index and 1 == 1 }.let { (a, b) -> a.map { it.value } to b.map { it.value } }
            runner.withPropertyValues(*on.toTypedArray()).run { context ->
                if (on.isEmpty() || off.isEmpty()) {
                    assertThat(context).describedAs("on=$on").hasNotFailed()
                } else {
                    assertThat(context).describedAs("on=$on").hasFailed()
                    assertThat(context.startupFailure).hasMessageContaining("함께 켜야 함: ${off.joinToString()}.")
                }
            }
        }
    }

    @Test
    fun explicitlyDisabledSwitchCountsAsOff() {
        val oneOff = switches.dropLast(1) + "finance.journal.retrospective.dynamodb.enabled=false"
        runner.withPropertyValues(*oneOff.toTypedArray()).run { context -> assertThat(context).hasFailed() }

        val allOff = listOf("finance.journal.idempotency.store=jpa") + switches.drop(1).map { it.replace("=true", "=false") }
        runner.withPropertyValues(*allOff.toTypedArray()).run { context -> assertThat(context).hasNotFailed() }
    }

    @Test
    fun switchValuesAreReadLikeTheBeanConditions() {
        // 빈 등록 조건은 대소문자를 가리지 않는다. TRUE 하나만 켠 조합이 꺼진 것으로 보이면 부분 조합이 기동된다.
        runner.withPropertyValues("finance.journal.mutation.dynamodb.enabled=TRUE").run { context -> assertThat(context).hasFailed() }
    }
}
