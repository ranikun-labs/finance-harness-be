package labs.ranikun.finance.journal.persistence

import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import java.net.URI

/**
 * DynamoDB 멱등성 저장소 설정. `finance.journal.idempotency.store=dynamodb`일 때만 등록된다.
 * 플래그가 꺼져 있으면 DynamoDbClient 빈도, AWS 자격 증명·리전도 필요 없다.
 *
 * 주의: 이 플래그만 켜면 멱등성 기록은 DynamoDB에, 저널 행은 PostgreSQL에 써서 두 저장소로 갈라진다.
 * 그래서 저널 DynamoDB 스위치는 모두 함께만 켤 수 있다([JournalDynamoDbSwitchGuard]).
 * 저널 경로의 구현은 모두 있지만 기존 데이터 이관과 운영 검증이 없다. 그때까지 local·test 프로필 밖에서 기동을 실패시킨다.
 * 남은 조건은 `docs/dynamodb-readstore-design.md`의 "켜기 전 남은 조건"이다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = JOURNAL_IDEMPOTENCY_STORE_PREFIX, name = [JOURNAL_IDEMPOTENCY_STORE_NAME], havingValue = "dynamodb")
@EnableConfigurationProperties(JournalIdempotencyDynamoDbProperties::class)
class JournalIdempotencyDynamoDbConfiguration(
    environment: Environment,
    private val properties: JournalIdempotencyDynamoDbProperties,
) {

    init {
        val profiles = environment.activeProfiles.map { it.lowercase() }.toSet()
        check(profiles.isNotEmpty() && profiles.all { it in ALLOWED_PROFILES }) {
            "finance.journal.idempotency.store=dynamodb 는 local 또는 test 프로필에서만 켤 수 있다. " +
                "남은 전환 조건: 기존 PostgreSQL 저널의 이관과 운영 검증이 끝나지 않았다. " +
                "docs/dynamodb-readstore-design.md 의 '켜기 전 남은 조건'을 닫은 뒤에 운영 프로필 허용을 검토한다."
        }
        check(properties.tableName.isNotBlank()) {
            "finance.journal.idempotency.dynamodb.table-name 이 비어 있다."
        }
        check(properties.region.isNotBlank()) {
            "finance.journal.idempotency.dynamodb.region 이 비어 있다."
        }
    }

    /** 이 모드에서만 등록되므로 PostgreSQL 모드에는 DynamoDB 지표가 없다. */
    @Bean
    fun dynamoDbJournalMetrics(registry: ObjectProvider<MeterRegistry>): DynamoDbJournalMetrics =
        registry.ifAvailable?.let(::DynamoDbJournalMetrics) ?: DynamoDbJournalMetrics.none()

    @Bean(destroyMethod = "close")
    fun journalIdempotencyDynamoDbClient(metrics: DynamoDbJournalMetrics): DynamoDbClient {
        val builder = DynamoDbClient.builder().region(Region.of(properties.region))
            .overrideConfiguration { it.addExecutionInterceptor(metrics) }
        if (properties.endpoint.isNotBlank()) {
            // 로컬 DynamoDB Local 전용. 실제 AWS에는 기본 엔드포인트를 쓴다.
            builder.endpointOverride(URI.create(properties.endpoint))
        }
        return builder.build()
    }

    /** 이름이 `db`라서 준비 상태(readiness) 묶음 설정을 모드별로 나누지 않아도 된다. 이 모드에는 데이터소스의 `db`가 없다. */
    @Bean
    fun dbHealthIndicator(client: DynamoDbClient) = DynamoDbJournalStoreHealthIndicator(client, properties.tableName)

    companion object {
        private val ALLOWED_PROFILES = setOf("local", "test")
    }
}

@ConfigurationProperties(prefix = "finance.journal.idempotency.dynamodb")
data class JournalIdempotencyDynamoDbProperties(
    val tableName: String = "",
    val region: String = "",
    val endpoint: String = "",
)
