package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.CurrentUserPort
import labs.ranikun.finance.journal.application.JournalCreateApplicationService
import labs.ranikun.finance.journal.application.JournalIdempotencyConstraintViolationDetector
import labs.ranikun.finance.journal.application.JournalIdempotencyRecovery
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import labs.ranikun.finance.journal.application.JournalCreateFingerprint

/**
 * 저장소 선택 플래그와 fail-fast 규칙을 실제 빈 등록 조건으로 확인한다. Docker·AWS 자격 증명은 필요 없다.
 */
class JournalIdempotencyStoreSelectionTests {

    private val runner = ApplicationContextRunner()
        .withUserConfiguration(
            JournalIdempotencyDynamoDbConfiguration::class.java,
            DynamoDbJournalIdempotencyRepositoryAdapter::class.java,
            JpaJournalIdempotencyRepositoryAdapter::class.java,
        )
        .withBean(JournalIdempotencyRecordJpaRepository::class.java, { Mockito.mock(JournalIdempotencyRecordJpaRepository::class.java) })

    private val dynamoProperties = arrayOf(
        "finance.journal.idempotency.store=dynamodb",
        "finance.journal.idempotency.dynamodb.table-name=finance-idem-test",
        "finance.journal.idempotency.dynamodb.region=us-east-1",
        "finance.journal.idempotency.dynamodb.endpoint=http://127.0.0.1:1",
    )

    @Test
    fun flagMissingKeepsJpaAndCreatesNoDynamoDbClient() {
        runner.run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).hasSingleBean(JournalIdempotencyRepository::class.java)
            assertThat(context).hasBean("jpaJournalIdempotencyRepositoryAdapter")
            assertThat(context).doesNotHaveBean("dynamoDbJournalIdempotencyRepositoryAdapter")
            assertThat(context).doesNotHaveBean(DynamoDbClient::class.java)
            assertThat(context.getBean(JournalIdempotencyRepository::class.java))
                .isInstanceOf(JpaJournalIdempotencyRepositoryAdapter::class.java)
        }
    }

    @Test
    fun explicitJpaKeepsJpaAndCreatesNoDynamoDbClient() {
        runner.withPropertyValues("finance.journal.idempotency.store=jpa").run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean(DynamoDbClient::class.java)
            assertThat(context).doesNotHaveBean("dynamoDbJournalIdempotencyRepositoryAdapter")
        }
    }

    @Test
    fun dynamoDbFlagOnLocalOrTestProfileSelectsDynamoDbAdapter() {
        runner.withPropertyValues(*dynamoProperties, "spring.profiles.active=test").run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).hasSingleBean(DynamoDbClient::class.java)
            assertThat(context.getBean(JournalIdempotencyRepository::class.java))
                .isInstanceOf(DynamoDbJournalIdempotencyRepositoryAdapter::class.java)
            assertThat(context).doesNotHaveBean("jpaJournalIdempotencyRepositoryAdapter")
        }
    }

    @Test
    fun dynamoDbFlagFailsFastOutsideLocalOrTestProfile() {
        runner.withPropertyValues(*dynamoProperties, "spring.profiles.active=dev").run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining(
                "finance.journal.idempotency.store=dynamodb 는 local 또는 test 프로필에서만 켤 수 있다",
            )
            assertThat(context.startupFailure).hasStackTraceContaining("단일 TransactWriteItems")
        }
    }

    @Test
    fun dynamoDbFlagFailsFastWithoutAnyActiveProfile() {
        runner.withPropertyValues(*dynamoProperties).run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("local 또는 test 프로필")
        }
    }

    @Test
    fun dynamoDbFlagFailsWhenTestProfileIsMixedWithProd() {
        runner.withPropertyValues(*dynamoProperties, "spring.profiles.active=test,prod").run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("local 또는 test 프로필에서만")
        }
    }

    @Test
    fun dynamoDbFlagFailsWhenLocalProfileIsMixedWithDev() {
        runner.withPropertyValues(*dynamoProperties, "spring.profiles.active=local,dev").run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("local 또는 test 프로필에서만")
        }
    }

    @Test
    fun dynamoDbFlagLeavesNoCreateUnitPortSoCreateServiceFailsToStart() {
        // 본문은 PostgreSQL, 멱등성 기록은 DynamoDB로 갈라지는 혼합 조합은 생성 단위 포트를 제공하지 않는다.
        val createRunner = runner
            .withUserConfiguration(JournalCreateApplicationService::class.java)
            .withBean(CurrentUserPort::class.java, { Mockito.mock(CurrentUserPort::class.java) })
            .withBean(JournalCreateFingerprint::class.java, { JournalCreateFingerprint() })
            .withBean(JournalIdempotencyRecovery::class.java, { Mockito.mock(JournalIdempotencyRecovery::class.java) })
            .withBean(JournalIdempotencyConstraintViolationDetector::class.java, { JournalIdempotencyConstraintViolationDetector() })
        createRunner.withPropertyValues(*dynamoProperties, "spring.profiles.active=test").run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("JournalCreateUnitPort")
        }
    }

    @Test
    fun dynamoDbFlagFailsWhenTableOrRegionMissing() {
        runner.withPropertyValues(
            "finance.journal.idempotency.store=dynamodb",
            "finance.journal.idempotency.dynamodb.region=us-east-1",
            "spring.profiles.active=local",
        ).run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("table-name")
        }
    }
}
