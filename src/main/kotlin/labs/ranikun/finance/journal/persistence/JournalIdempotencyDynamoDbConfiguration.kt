package labs.ranikun.finance.journal.persistence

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
 * 그래서 생성 단위 포트 빈은 별도 명시 플래그(`finance.journal.create-unit.dynamodb.enabled`)가 있을 때만 DynamoDB로 등록된다.
 * 남은 전환 조건: 저널 수정·삭제·회고와 삭제 목록(조회는 별도 스위치) 동시 패자 복구(JournalIdempotencyRecovery)가 아직 PostgreSQL을 읽는다.
 * 이 경로들이 옮겨지기 전까지 운영·DEV에서 켜지 않는다. 지금은 local·test 프로필 밖에서 기동을 실패시킨다.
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
                "남은 전환 조건: 저널 수정·삭제·회고와 삭제 목록(조회는 별도 스위치) 동시 패자 복구가 아직 PostgreSQL을 읽는다. " +
                "이 경로들이 DynamoDB로 옮겨진 뒤에 운영 프로필 허용을 검토한다."
        }
        check(properties.tableName.isNotBlank()) {
            "finance.journal.idempotency.dynamodb.table-name 이 비어 있다."
        }
        check(properties.region.isNotBlank()) {
            "finance.journal.idempotency.dynamodb.region 이 비어 있다."
        }
    }

    @Bean(destroyMethod = "close")
    fun journalIdempotencyDynamoDbClient(): DynamoDbClient {
        val builder = DynamoDbClient.builder().region(Region.of(properties.region))
        if (properties.endpoint.isNotBlank()) {
            // 로컬 DynamoDB Local 전용. 실제 AWS에는 기본 엔드포인트를 쓴다.
            builder.endpointOverride(URI.create(properties.endpoint))
        }
        return builder.build()
    }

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
