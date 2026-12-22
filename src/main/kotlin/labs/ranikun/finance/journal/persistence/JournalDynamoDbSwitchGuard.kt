package labs.ranikun.finance.journal.persistence

import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.context.EnvironmentAware
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

/**
 * 저널 DynamoDB 스위치는 모두 켜거나 모두 꺼야 한다. 일부만 켜면 한 저널의 자료가 두 저장소로 갈라지므로 기동을 거부한다.
 *
 * 어느 스위치가 빠졌는지와 무관하게 같은 규칙이 걸리도록, 각 어댑터가 아니라 항상 등록되는 이 검사 한 곳에서 본다.
 * 빈을 만들기 전에 실행되므로 거부된 조합에서는 DB 연결이나 Flyway 적용도 일어나지 않는다.
 * 허용 프로필은 [JournalIdempotencyDynamoDbConfiguration]이 따로 확인한다.
 */
@Component
class JournalDynamoDbSwitchGuard : BeanFactoryPostProcessor, EnvironmentAware {

    private lateinit var environment: Environment

    override fun setEnvironment(environment: Environment) {
        this.environment = environment
    }

    override fun postProcessBeanFactory(beanFactory: ConfigurableListableBeanFactory) {
        // 대소문자 비교는 빈 등록 조건(ConditionalOnProperty)과 같게 맞춘다. 다르면 켜진 스위치를 꺼진 것으로 볼 수 있다.
        val (on, off) = SWITCHES.entries.partition { (key, value) -> environment.getProperty(key).equals(value, ignoreCase = true) }
        check(on.isEmpty() || off.isEmpty()) {
            "저널 DynamoDB 스위치는 모두 함께 켜거나 모두 꺼야 한다. " +
                "켜짐: ${on.joinToString { it.key }}. 함께 켜야 함: ${off.joinToString { "${it.key}=${it.value}" }}."
        }
    }

    companion object {
        /** 스위치 전체 이름과 DynamoDB를 고르는 값. 저널 저장소를 DynamoDB로 옮기는 스위치를 더하면 여기에도 더한다. */
        internal val SWITCHES: Map<String, String> = mapOf(
            "$JOURNAL_IDEMPOTENCY_STORE_PREFIX.$JOURNAL_IDEMPOTENCY_STORE_NAME" to "dynamodb",
            "$JOURNAL_CREATE_UNIT_DYNAMODB_PREFIX.$JOURNAL_CREATE_UNIT_DYNAMODB_ENABLED" to "true",
            "$JOURNAL_READ_STORE_DYNAMODB_PREFIX.$JOURNAL_READ_STORE_DYNAMODB_ENABLED" to "true",
            "$JOURNAL_MUTATION_DYNAMODB_PREFIX.$JOURNAL_MUTATION_DYNAMODB_ENABLED" to "true",
            "$JOURNAL_RETROSPECTIVE_DYNAMODB_PREFIX.$JOURNAL_RETROSPECTIVE_DYNAMODB_ENABLED" to "true",
        )
    }
}
