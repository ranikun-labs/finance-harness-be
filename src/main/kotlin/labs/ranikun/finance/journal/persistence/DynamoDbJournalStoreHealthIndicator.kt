package labs.ranikun.finance.journal.persistence

import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import java.time.Duration

/**
 * DynamoDB 모드의 `db` 상태 확인. 저널 테이블을 한 번 읽어 본 뒤에는 다시 부르지 않고 계속 정상으로 답한다.
 *
 * - 첫 확인: 없는 항목을 GetItem 한 번으로 읽는다. 테이블 이름, 리전, 권한이 틀린 배포가 트래픽을 받기 전에 걸러진다.
 *   앱이 이미 쓰는 권한이라 DescribeTable 같은 권한을 더하지 않는다.
 * - 확인 뒤: DynamoDB는 모든 인스턴스가 함께 쓰는 관리형 서비스다. 일시 장애 때 모든 인스턴스를 한꺼번에 빼도 나아지지 않고
 *   저널과 무관한 API까지 멈춘다. 그때는 요청별 오류와 지표로 드러나게 하고 주기적인 읽기 부하도 만들지 않는다.
 */
class DynamoDbJournalStoreHealthIndicator(
    private val client: DynamoDbClient,
    private val tableName: String,
) : HealthIndicator {

    @Volatile
    private var confirmed = false

    override fun health(): Health {
        if (confirmed) return Health.up().build()
        return try {
            client.getItem(PROBE.toBuilder().tableName(tableName).build())
            confirmed = true
            Health.up().build()
        } catch (exception: SdkException) {
            // 예외 메시지에 계정·테이블 정보가 섞일 수 있어 종류만 남긴다.
            Health.down().withDetail("error", exception.javaClass.simpleName).build()
        }
    }

    private companion object {
        /** 상태 확인 호출이 SDK 기본 재시도만큼 오래 매달리지 않게 한다. */
        val TIMEOUT: Duration = Duration.ofSeconds(2)
        val KEY: AttributeValue = AttributeValue.builder().s("HEALTH#READINESS").build()
        val PROBE: GetItemRequest = GetItemRequest.builder()
            .key(mapOf("pk" to KEY, "sk" to KEY))
            .overrideConfiguration { it.apiCallTimeout(TIMEOUT) }
            .build()
    }
}
