package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.journal.application.JournalDeletedListPort
import labs.ranikun.finance.journal.application.JournalMutationUnitPort
import labs.ranikun.finance.journal.application.JournalRetrospectivePort
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Clock

/**
 * 수정·삭제·복구·삭제 목록·회고 저장소의 선택 스위치와 시작 거부 규칙을 빈 등록 조건으로 확인한다. Docker·AWS 자격 증명은 필요 없다.
 */
class DynamoDbJournalMutationStartupTests {

    private val switches = listOf(
        "finance.journal.idempotency.store=dynamodb",
        "finance.journal.create-unit.dynamodb.enabled=true",
        "finance.journal.read-store.dynamodb.enabled=true",
        MUTATION_ON,
        "finance.journal.retrospective.dynamodb.enabled=true",
    )

    private val runner = ApplicationContextRunner()
        .withUserConfiguration(
            JournalDynamoDbSwitchGuard::class.java,
            JournalIdempotencyDynamoDbConfiguration::class.java,
            JdbcJournalMutationUnitAdapter::class.java,
            JdbcJournalDeletedListAdapter::class.java,
            DynamoDbJournalMutationUnitAdapter::class.java,
            DynamoDbJournalDeletedListAdapter::class.java,
            JdbcJournalRetrospectiveAdapter::class.java,
            DynamoDbJournalRetrospectiveAdapter::class.java,
        )
        .withBean(JdbcTemplate::class.java, { Mockito.mock(JdbcTemplate::class.java) })
        .withBean(Clock::class.java, { Clock.systemUTC() })
        .withPropertyValues(
            "finance.journal.idempotency.dynamodb.table-name=t",
            "finance.journal.idempotency.dynamodb.region=us-east-1",
            "finance.journal.idempotency.dynamodb.endpoint=http://127.0.0.1:1",
        )

    @Test
    fun defaultKeepsPostgresForEveryPort() {
        runner.run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context.getBean(JournalMutationUnitPort::class.java)).isInstanceOf(JdbcJournalMutationUnitAdapter::class.java)
            assertThat(context.getBean(JournalDeletedListPort::class.java)).isInstanceOf(JdbcJournalDeletedListAdapter::class.java)
            assertThat(context.getBean(JournalRetrospectivePort::class.java)).isInstanceOf(JdbcJournalRetrospectiveAdapter::class.java)
        }
    }

    @Test
    fun allSwitchesMoveEveryPortTogether() {
        runner.withPropertyValues("spring.profiles.active=test", *switches.toTypedArray()).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context.getBean(JournalMutationUnitPort::class.java)).isInstanceOf(DynamoDbJournalMutationUnitAdapter::class.java)
            assertThat(context.getBean(JournalDeletedListPort::class.java)).isInstanceOf(DynamoDbJournalDeletedListAdapter::class.java)
            assertThat(context.getBean(JournalRetrospectivePort::class.java)).isInstanceOf(DynamoDbJournalRetrospectiveAdapter::class.java)
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "finance.journal.create-unit.dynamodb.enabled",
            "finance.journal.read-store.dynamodb.enabled",
            "finance.journal.retrospective.dynamodb.enabled",
        ],
    )
    fun mutationWithoutAnotherDynamoDbPathIsRejected(missing: String) {
        val rest = switches.filterNot { it.startsWith(missing) }.toTypedArray()
        runner.withPropertyValues("spring.profiles.active=test", *rest).run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("함께 켜야 함: $missing=true.")
        }
    }

    @Test
    fun mutationWithoutTheDynamoDbStoreIsRejected() {
        runner.withPropertyValues("spring.profiles.active=test", MUTATION_ON).run { context ->
            assertThat(context).hasFailed()
        }
    }

    @Test
    fun allSwitchesAreStillRejectedOutsideLocalAndTest() {
        runner.withPropertyValues("spring.profiles.active=dev", *switches.toTypedArray()).run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("finance.journal.idempotency.store=dynamodb 는 local 또는 test 프로필에서만 켤 수 있다")
        }
    }

    private companion object {
        const val MUTATION_ON = "finance.journal.mutation.dynamodb.enabled=true"
    }
}
