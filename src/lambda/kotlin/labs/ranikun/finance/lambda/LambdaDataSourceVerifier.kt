package labs.ranikun.finance.lambda

import com.zaxxer.hikari.HikariDataSource
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.core.env.Environment

/**
 * 만들어진 HikariDataSource를 연결 전에 한 번 더 검사한다(RPL-637 검수, 목록 검사의 빈틈을 막는 최종 단계).
 * 목록 검사(이름·URL)를 통과한 뒤에도 다음이 남아 있으면 시작을 멈춘다. 연결은 하지 않는다.
 * - 실제 JDBC 주소가 확정된 주소(`spring.datasource.url`)와 정확히 같아야 한다.
 * - dataSourceClassName·dataSourceJNDI는 비어 있어야 한다(다른 DataSource 경로 차단).
 * - dataSourceProperties에 ssl*·socketFactory*·password·user·username·url이 없어야 한다.
 * 오류 문구에는 속성 이름만 남긴다. 주소·값은 남기지 않는다.
 */
object LambdaDataSourceVerifier {

    fun verifyBuilt(hikari: HikariDataSource, expectedUrl: String?) {
        if (expectedUrl == null || hikari.jdbcUrl != expectedUrl) {
            fail("connection URL", "differs from the fixed TLS setting")
        }
        if (!hikari.dataSourceClassName.isNullOrBlank()) fail("dataSourceClassName", "must be empty")
        if (!hikari.dataSourceJNDI.isNullOrBlank()) fail("dataSourceJNDI", "must be empty")
        for (name in hikari.dataSourceProperties.stringPropertyNames()) {
            if (ProtectedValueEnvironmentPostProcessor.isForbiddenDbOverride(DATA_SOURCE_PROPERTIES_PREFIX + name)) {
                fail(DATA_SOURCE_PROPERTIES_PREFIX + name, "is not allowed in the data source properties")
            }
        }
    }

    private fun fail(subject: String, reason: String): Nothing =
        throw ProtectedValueException("datasource check stopped at [$subject]: $reason")

    private const val DATA_SOURCE_PROPERTIES_PREFIX = "spring.datasource.hikari.data-source-properties."
}

/** lambda 프로필에서만 만들어지는 검사 빈. 연결 객체가 만들어진 직후(연결 전) 검사한다. */
@Configuration(proxyBeanMethods = false)
@Profile(ProtectedValueEnvironmentPostProcessor.LAMBDA_PROFILE)
class LambdaDataSourceConfiguration {

    companion object {
        @Bean
        @JvmStatic
        fun lambdaDataSourceVerifier(environment: Environment): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any? {
                if (bean is HikariDataSource) {
                    LambdaDataSourceVerifier.verifyBuilt(bean, environment.getProperty(ProtectedValueEnvironmentPostProcessor.DB_URL_PROPERTY))
                }
                return bean
            }
        }
    }
}
