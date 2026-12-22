package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.CurrentUserPort
import labs.ranikun.finance.journal.application.JournalCreateApplicationService
import labs.ranikun.finance.journal.application.JournalCreateUnitPort
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.application.JournalIdempotencyConstraintViolationDetector
import labs.ranikun.finance.journal.application.JournalIdempotencyRecovery
import labs.ranikun.finance.journal.application.JournalStore
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.jdbc.core.JdbcTemplate
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import labs.ranikun.finance.journal.application.JournalCreateFingerprint
import java.time.Clock

/**
 * 저장소 선택 플래그와 fail-fast 규칙을 실제 빈 등록 조건으로 확인한다. Docker·AWS 자격 증명은 필요 없다.
 */
class JournalIdempotencyStoreSelectionTests {

    private val runner = ApplicationContextRunner()
        .withUserConfiguration(
            JournalDynamoDbSwitchGuard::class.java,
            JournalIdempotencyDynamoDbConfiguration::class.java,
            DynamoDbJournalIdempotencyRepositoryAdapter::class.java,
            JpaJournalIdempotencyRepositoryAdapter::class.java,
        )
        .withBean(JournalIdempotencyRecordJpaRepository::class.java, { Mockito.mock(JournalIdempotencyRecordJpaRepository::class.java) })

    /**
     * 생성 단위 포트의 JPA 구현([JpaJournalCreateUnitAdapter])과 그 의존 빈을 모의로 등록한 runner.
     * 어댑터의 조건 애노테이션이 실제로 포트 빈을 켜고 끄는지 확인하려면 어댑터가 등록돼 있어야 한다.
     */
    private val createUnitRunner = runner
        .withUserConfiguration(JpaJournalCreateUnitAdapter::class.java)
        .withBean(JournalIdGenerator::class.java, { Mockito.mock(JournalIdGenerator::class.java) })
        .withBean(JournalStore::class.java, { Mockito.mock(JournalStore::class.java) })
        .withBean(JdbcTemplate::class.java, { Mockito.mock(JdbcTemplate::class.java) })
        .withBean(Clock::class.java, { Clock.systemUTC() })

    /** 생성 서비스까지 조립해 포트 빈 유무가 기동 결과로 드러나게 하는 runner. */
    private val createServiceRunner = createUnitRunner
        .withUserConfiguration(JournalCreateApplicationService::class.java)
        .withBean(CurrentUserPort::class.java, { Mockito.mock(CurrentUserPort::class.java) })
        .withBean(JournalCreateFingerprint::class.java, { JournalCreateFingerprint() })
        .withBean(JournalIdempotencyRecovery::class.java, { Mockito.mock(JournalIdempotencyRecovery::class.java) })
        .withBean(JournalIdempotencyConstraintViolationDetector::class.java, { JournalIdempotencyConstraintViolationDetector() })

    /** 다른 저널 스위치는 끄고 멱등성 저장소만 DynamoDB로 고른 부분 조합. */
    private val storeOnlyProperties = arrayOf(
        "finance.journal.idempotency.store=dynamodb",
        "finance.journal.idempotency.dynamodb.table-name=finance-idem-test",
        "finance.journal.idempotency.dynamodb.region=us-east-1",
        "finance.journal.idempotency.dynamodb.endpoint=http://127.0.0.1:1",
    )

    private val otherSwitches = arrayOf(
        "finance.journal.create-unit.dynamodb.enabled=true",
        "finance.journal.read-store.dynamodb.enabled=true",
        "finance.journal.mutation.dynamodb.enabled=true",
        "finance.journal.retrospective.dynamodb.enabled=true",
    )

    /** 저널 DynamoDB 스위치를 모두 켠 조합. 어댑터는 각 runner에 등록한 것만 만들어진다. */
    private val dynamoProperties = arrayOf(*storeOnlyProperties, *otherSwitches)

    @Test
    fun flagMissingKeepsJpaAndCreatesNoDynamoDbClient() {
        runner.run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).hasSingleBean(JournalIdempotencyRepository::class.java)
            assertThat(context).hasBean("jpaJournalIdempotencyRepositoryAdapter")
            assertThat(context).doesNotHaveBean("dynamoDbJournalIdempotencyRepositoryAdapter")
            assertThat(context).doesNotHaveBean(DynamoDbClient::class.java)
            assertThat(context).doesNotHaveBean(DynamoDbJournalMetrics::class.java)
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
            val client = context.getBean(DynamoDbClient::class.java)
            assertThat(client.serviceClientConfiguration().overrideConfiguration().executionInterceptors())
                .contains(context.getBean(DynamoDbJournalMetrics::class.java))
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
            assertThat(context.startupFailure).hasStackTraceContaining("남은 전환 조건")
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
    fun jpaFlagRegistersCreateUnitPortAndAssemblesCreateService() {
        createServiceRunner.withPropertyValues("finance.journal.idempotency.store=jpa").run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).hasSingleBean(JournalCreateUnitPort::class.java)
            assertThat(context.getBean(JournalCreateUnitPort::class.java))
                .isInstanceOf(JpaJournalCreateUnitAdapter::class.java)
            assertThat(context).hasSingleBean(JournalCreateApplicationService::class.java)
        }
    }

    @Test
    fun missingFlagDefaultsToJpaCreateUnitPortAndAssemblesCreateService() {
        createServiceRunner.run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context.getBean(JournalCreateUnitPort::class.java))
                .isInstanceOf(JpaJournalCreateUnitAdapter::class.java)
            assertThat(context).hasSingleBean(JournalCreateApplicationService::class.java)
        }
    }

    @Test
    fun dynamoDbFlagRemovesCreateUnitPortSoCreateServiceFailsToStart() {
        // JPA 생성 단위는 DynamoDB 저장소에서 대신 쓰이지 않는다(본문은 PostgreSQL, 기록은 DynamoDB로 갈라지는 것을 막는다).
        // 어댑터가 등록된 runner에서 실패해야 조건 애노테이션이 포트를 실제로 끈다는 뜻이 된다.
        createServiceRunner.withPropertyValues(*dynamoProperties, "spring.profiles.active=test").run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("JournalCreateUnitPort")
        }
    }

    @Test
    fun dynamoDbFlagLeavesAdapterUnregisteredWhenContextStarts() {
        // 실패 컨텍스트에는 빈 검사를 쓸 수 없으므로, 기동되는 runner에서 어댑터·포트 부재를 직접 확인한다.
        createUnitRunner.withPropertyValues(*dynamoProperties, "spring.profiles.active=test").run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean(JpaJournalCreateUnitAdapter::class.java)
            assertThat(context).doesNotHaveBean(JournalCreateUnitPort::class.java)
        }
    }

    @Test
    fun unknownStoreValueRemovesCreateUnitPortSoCreateServiceFailsToStart() {
        // 오타(dynmodb)는 어떤 저장소 빈도 켜지 않으므로 포트도 없고 생성 서비스 기동이 실패해야 한다.
        createServiceRunner.withPropertyValues(
            "finance.journal.idempotency.store=dynmodb",
            "spring.profiles.active=test",
        ).run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("JournalCreateUnitPort")
        }
    }

    @Test
    fun unknownStoreValueLeavesAdapterUnregisteredWhenContextStarts() {
        createUnitRunner.withPropertyValues(
            "finance.journal.idempotency.store=dynmodb",
            "spring.profiles.active=test",
        ).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean(JpaJournalCreateUnitAdapter::class.java)
            assertThat(context).doesNotHaveBean(JournalCreateUnitPort::class.java)
        }
    }

    /** 생성 단위 DynamoDB 어댑터를 명시 플래그 뒤에서만 등록하는지 확인하는 runner. */
    private val dynamoCreateUnitRunner = runner
        .withUserConfiguration(DynamoDbJournalCreateUnitAdapter::class.java)
        .withBean(JournalIdGenerator::class.java, { Mockito.mock(JournalIdGenerator::class.java) })
        .withBean(Clock::class.java, { Clock.systemUTC() })

    @Test
    fun dynamoDbStoreWithoutTheExplicitCreateUnitFlagIsRejected() {
        // store=dynamodb만으로는 생성 단위가 DynamoDB로 바뀌지 않는다. 그 상태로 기동하지 못하고 빠진 플래그를 알려야 한다.
        dynamoCreateUnitRunner.withPropertyValues(*storeOnlyProperties, "spring.profiles.active=test").run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("finance.journal.create-unit.dynamodb.enabled=true")
        }
    }

    @Test
    fun createUnitDynamoDbAdapterRegistersOnlyUnderExplicitFlagWithDynamoDbStore() {
        dynamoCreateUnitRunner.withPropertyValues(
            *dynamoProperties,
            "spring.profiles.active=test",
        ).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).hasSingleBean(JournalCreateUnitPort::class.java)
            assertThat(context.getBean(JournalCreateUnitPort::class.java))
                .isInstanceOf(DynamoDbJournalCreateUnitAdapter::class.java)
            assertThat(context).doesNotHaveBean(JpaJournalCreateUnitAdapter::class.java)
        }
    }

    @Test
    fun createUnitDynamoDbFlagWithJpaStoreIsRejected() {
        dynamoCreateUnitRunner.withPropertyValues(
            "finance.journal.create-unit.dynamodb.enabled=true",
            "finance.journal.idempotency.store=jpa",
        ).run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("finance.journal.idempotency.store=dynamodb")
        }
    }

    @Test
    fun dynamoDbFlagFailsWhenTableOrRegionMissing() {
        runner.withPropertyValues(
            "finance.journal.idempotency.store=dynamodb",
            *otherSwitches,
            "finance.journal.idempotency.dynamodb.region=us-east-1",
            "spring.profiles.active=local",
        ).run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("table-name")
        }
    }
}
