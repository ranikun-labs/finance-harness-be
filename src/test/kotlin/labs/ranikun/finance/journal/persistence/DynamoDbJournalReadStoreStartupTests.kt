package labs.ranikun.finance.journal.persistence

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import software.amazon.awssdk.services.dynamodb.DynamoDbClient

/**
 * 조회 저장소 선택 스위치와 시작 거부 규칙을 빈 등록 조건으로 확인한다. Docker·AWS 자격 증명은 필요 없다.
 */
class DynamoDbJournalReadStoreStartupTests {

    private val runner = ApplicationContextRunner()
        .withUserConfiguration(JournalDynamoDbSwitchGuard::class.java, DynamoDbJournalReadStore::class.java)
        .withBean(DynamoDbClient::class.java, { Mockito.mock(DynamoDbClient::class.java) })
        .withBean(JournalIdempotencyDynamoDbProperties::class.java, {
            JournalIdempotencyDynamoDbProperties(tableName = "t", region = "us-east-1")
        })

    private val readOn = "finance.journal.read-store.dynamodb.enabled=true"
    private val createOn = "finance.journal.create-unit.dynamodb.enabled=true"
    private val storeDynamo = "finance.journal.idempotency.store=dynamodb"
    private val mutationOn = "finance.journal.mutation.dynamodb.enabled=true"
    private val retrospectiveOn = "finance.journal.retrospective.dynamodb.enabled=true"

    @Test
    fun defaultKeepsDynamoDbReadStoreOff() {
        runner.run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean(DynamoDbJournalReadStore::class.java)
        }
    }

    @Test
    fun readOnlyWithoutCreateAndIdempotencyDynamoDbIsRejected() {
        runner.withPropertyValues(readOn).run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("finance.journal.idempotency.store=dynamodb")
        }
    }

    @Test
    fun readWithCreateButDifferentIdempotencyStoreIsRejected() {
        runner.withPropertyValues(readOn, createOn, "finance.journal.idempotency.store=jpa").run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("finance.journal.idempotency.store=dynamodb")
        }
    }

    @Test
    fun readWithIdempotencyDynamoDbButNoCreateUnitIsRejected() {
        runner.withPropertyValues(readOn, storeDynamo).run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("finance.journal.create-unit.dynamodb.enabled=true")
        }
    }

    @Test
    fun allSwitchesOnStartsWithDynamoDbReadStore() {
        runner.withPropertyValues(readOn, createOn, storeDynamo, mutationOn, retrospectiveOn).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).hasSingleBean(DynamoDbJournalReadStore::class.java)
        }
    }
}
