package labs.ranikun.finance.common.persistence

import labs.ranikun.finance.journal.persistence.JOURNAL_IDEMPOTENCY_STORE_NAME
import labs.ranikun.finance.journal.persistence.JOURNAL_IDEMPOTENCY_STORE_PREFIX
import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter
import org.springframework.boot.autoconfigure.AutoConfigurationMetadata
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.EnvironmentAware
import org.springframework.core.env.Environment

/**
 * PostgreSQL을 쓰는 빈에 붙인다. 저널이 PostgreSQL에 있을 때(기본)만 등록된다.
 * 이 서비스에서 PostgreSQL을 쓰는 도메인은 저널뿐이라 저널 저장소 선택을 그대로 따른다.
 * 스위치 일부만 켠 조합은 `JournalDynamoDbSwitchGuard`가 막으므로 저장소 값 하나만 보면 된다.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@ConditionalOnProperty(
    prefix = JOURNAL_IDEMPOTENCY_STORE_PREFIX,
    name = [JOURNAL_IDEMPOTENCY_STORE_NAME],
    havingValue = "jpa",
    matchIfMissing = true,
)
annotation class ConditionalOnPostgresStore

/**
 * 저널이 DynamoDB에 있으면 데이터소스 자동 구성을 뺀다(`META-INF/spring.factories`에 등록).
 * Flyway, Hibernate, JPA 리포지토리, JdbcTemplate, 트랜잭션 관리자, `db` 상태 확인, 연결 풀 지표는 모두 데이터소스가 있을 때만
 * 구성되므로 함께 빠진다. 그 밖의 값에서는 아무것도 바꾸지 않는다.
 */
class PostgresAutoConfigurationFilter : AutoConfigurationImportFilter, EnvironmentAware {

    private lateinit var environment: Environment

    override fun setEnvironment(environment: Environment) {
        this.environment = environment
    }

    override fun match(autoConfigurationClasses: Array<String?>, metadata: AutoConfigurationMetadata): BooleanArray {
        val store = environment.getProperty("$JOURNAL_IDEMPOTENCY_STORE_PREFIX.$JOURNAL_IDEMPOTENCY_STORE_NAME")
        val withoutPostgres = store.equals("dynamodb", ignoreCase = true)
        return BooleanArray(autoConfigurationClasses.size) { !withoutPostgres || autoConfigurationClasses[it] != DATA_SOURCE }
    }

    private companion object {
        const val DATA_SOURCE = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"
    }
}
