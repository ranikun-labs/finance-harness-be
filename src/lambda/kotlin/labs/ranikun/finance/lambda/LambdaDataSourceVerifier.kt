package labs.ranikun.finance.lambda

import com.zaxxer.hikari.HikariDataSource
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import javax.sql.DataSource

/**
 * 만들어진 DataSource(프록시면 안쪽 HikariDataSource)를 연결 전에 다시 검사한다(RPL-637 검수, 목록 검사의 빈틈을 막는 최종 단계).
 * 환경 값과 비교하지 않고 Hikari가 실제로 가진 주소를 직접 검사한다. 연결은 하지 않는다.
 * - 주소에 플레이스홀더·이스케이프 문자가 없고 `jdbc:postgresql://`로 시작해야 한다.
 * - `sslmode=verify-full`이 정확히 1개, `sslrootcert`가 정확히 1개이며 CA 경로가 고정 경로와 같아야 한다.
 * - ssl·sslfactory·socketFactory 계열 우회 파라미터가 없어야 한다.
 * - dataSourceClassName·dataSourceJNDI는 비어 있어야 한다.
 * - dataSourceProperties에 ssl*·socketFactory*·password·user·username·url이 없어야 한다.
 * 오류 문구에는 속성 이름만 남긴다. 주소·값은 남기지 않는다.
 */
object LambdaDataSourceVerifier {

    /**
     * DataSource 빈을 검사한다. `connection-fetch=lazy` 등으로 Boot이 감싼 프록시면 unwrap해 뒤의 Hikari를 검사한다.
     * 빈 종류나 BPP 실행 순서에 기대지 않는다. Hikari를 찾지 못하면 연결 전에 거절한다.
     */
    fun verifyDataSource(bean: DataSource, caPath: String): HikariDataSource {
        val hikari = unwrapHikari(bean) ?: fail("DataSource", "is not a HikariDataSource or a wrapper of one")
        verifyBuilt(hikari, caPath)
        return hikari
    }

    private fun unwrapHikari(bean: DataSource): HikariDataSource? =
        try {
            if (bean.isWrapperFor(HikariDataSource::class.java)) bean.unwrap(HikariDataSource::class.java) else null
        } catch (_: Exception) {
            null
        }

    fun verifyBuilt(hikari: HikariDataSource, caPath: String) {
        val url = hikari.jdbcUrl
        if (url == null || !url.startsWith(ProtectedValueEnvironmentPostProcessor.JDBC_PREFIX)) {
            fail("connection URL", "must be a jdbc:postgresql URL")
        }
        if (url.any { it == '$' || it == '{' || it == '}' || it == '\\' }) {
            fail("connection URL", "contains placeholder or escape syntax")
        }
        val params = url.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
        val names = params.map { it.substringBefore('=').lowercase() }
        val sslModes = params.filter { it.substringBefore('=').lowercase() == "sslmode" }.map { it.substringAfter('=', "") }
        val rootCerts = params.filter { it.substringBefore('=').lowercase() == "sslrootcert" }.map { it.substringAfter('=', "") }
        if (sslModes != listOf(ProtectedValueEnvironmentPostProcessor.SSL_MODE)) {
            fail("connection URL", "sslmode must be exactly one verify-full")
        }
        if (rootCerts != listOf(caPath)) fail("connection URL", "sslrootcert must be the bundled RDS CA")
        for (name in names) {
            val isAllowed = name == "sslmode" || name == "sslrootcert"
            if (!isAllowed && (ProtectedValueEnvironmentPostProcessor.isBypassUrlParam(name) ||
                    name.startsWith("ssl") || name.startsWith("socketfactory"))
            ) {
                fail("connection URL", "contains an SSL or socket override parameter")
            }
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
        fun lambdaDataSourceVerifier(): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any? {
                if (bean is DataSource) {
                    LambdaDataSourceVerifier.verifyDataSource(bean, ProtectedValueEnvironmentPostProcessor.runtimeCaPath())
                }
                return bean
            }
        }
    }
}
