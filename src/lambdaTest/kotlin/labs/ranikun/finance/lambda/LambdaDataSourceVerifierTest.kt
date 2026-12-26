package labs.ranikun.finance.lambda

import com.zaxxer.hikari.HikariDataSource
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy

/**
 * 최종 DataSource 검사 시험(RPL-637 검수). 목록 검사를 거치지 않고 Hikari 객체를 직접 만든다.
 * 연결은 하지 않는다. 오류 문구에는 주소·값이 없어야 한다.
 */
class LambdaDataSourceVerifierTest {

    private val ca = "/var/task/rds-ca.pem"

    private val expected = "jdbc:postgresql://db.example.internal:5432/finance?sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem"

    private fun dataSource(url: String = expected): HikariDataSource = HikariDataSource().apply { jdbcUrl = url }

    @Test
    fun builtDataSourceWithTheFixedUrlAndNoOverridesPasses() {
        assertThatCode { LambdaDataSourceVerifier.verifyBuilt(dataSource(), ca) }.doesNotThrowAnyException()
    }

    @Test
    fun builtDataSourceWithAnotherUrlIsRejectedWithoutTheUrl() {
        // 목록 검사를 거치지 않은 직접 만든 객체: 주소가 확정 값과 다르면 연결 전에 멈춘다.
        assertThatThrownBy {
            LambdaDataSourceVerifier.verifyBuilt(dataSource("jdbc:postgresql://db.example.internal:5432/finance?sslmode=disable"), ca)
        }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("connection URL")
            .hasMessageNotContaining("sslmode=disable")
            .hasMessageNotContaining("db.example.internal")
    }

    /** 최종 검사는 환경 값이 아니라 Hikari가 가진 주소를 직접 본다. 이스케이프된 자리표시는 그대로 거절한다. */
    @Test
    fun escapedPlaceholderInTheFinalUrlIsRejected() {
        val ds = dataSource("jdbc:postgresql://db.example.internal:5432/finance?sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem&x=\\\${EVIL}")
        assertThatThrownBy { LambdaDataSourceVerifier.verifyBuilt(ds, ca) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("placeholder or escape")
            .hasMessageNotContaining("EVIL")
    }

    @Test
    fun twoSslModesInTheFinalUrlAreRejected() {
        val ds = dataSource("jdbc:postgresql://db.example.internal:5432/finance?sslmode=verify-full&sslmode=disable&sslrootcert=/var/task/rds-ca.pem")
        assertThatThrownBy { LambdaDataSourceVerifier.verifyBuilt(ds, ca) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("sslmode")
            .hasMessageNotContaining("disable")
    }

    @Test
    fun builtDataSourceWithSslFactoryPropertyIsRejected() {
        val ds = dataSource().apply { dataSourceProperties.setProperty("sslfactory", "org.postgresql.ssl.NonValidatingFactory") }
        assertThatThrownBy { LambdaDataSourceVerifier.verifyBuilt(ds, ca) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("sslfactory")
            .hasMessageNotContaining("NonValidatingFactory")
    }

    @Test
    fun builtDataSourceWithSocketFactoryPropertyIsRejected() {
        val ds = dataSource().apply { dataSourceProperties.setProperty("socketFactory", "x.Y") }
        assertThatThrownBy { LambdaDataSourceVerifier.verifyBuilt(ds, ca) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("socketFactory")
            .hasMessageNotContaining("x.Y")
    }

    @Test
    fun builtDataSourceWithDataSourceClassNameIsRejected() {
        val ds = dataSource().apply { dataSourceClassName = "org.postgresql.ds.PGSimpleDataSource" }
        assertThatThrownBy { LambdaDataSourceVerifier.verifyBuilt(ds, ca) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("dataSourceClassName")
    }

    @Test
    fun builtDataSourceWithJndiIsRejected() {
        val ds = dataSource().apply { dataSourceJNDI = "java:comp/env/jdbc/finance" }
        assertThatThrownBy { LambdaDataSourceVerifier.verifyBuilt(ds, ca) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("dataSourceJNDI")
            .hasMessageNotContaining("java:comp")
    }

    /**
     * spring.datasource.connection-fetch=lazy면 Boot이 DataSource를 프록시로 감싼다. `bean is HikariDataSource`는 거짓이므로
     * 프록시 뒤의 Hikari를 unwrap해서 검사해야 한다. 수정 전에는 이 경로가 검사 없이 통과했다.
     */
    @Test
    fun lazyProxyAroundAnUnsafeHikariIsRejectedThroughTheBeanPostProcessor() {
        val proxy = LazyConnectionDataSourceProxy(dataSource("jdbc:postgresql://db.example.internal:5432/finance?sslmode=disable"))
        assertThatThrownBy { bpp().postProcessAfterInitialization(proxy, "dataSource") }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("connection URL")
            .hasMessageNotContaining("sslmode=disable")
    }

    @Test
    fun lazyProxyAroundTheFixedHikariPasses() {
        val proxy = LazyConnectionDataSourceProxy(dataSource())
        assertThatCode { bpp().postProcessAfterInitialization(proxy, "dataSource") }.doesNotThrowAnyException()
    }

    /** Hikari를 끝내 찾지 못하는 DataSource는 연결 전에 거절한다. */
    @Test
    fun dataSourceWithoutAHikariBehindItIsRejected() {
        val plain = DriverManagerDataSource("jdbc:postgresql://db.example.internal:5432/finance?sslmode=disable")
        assertThatThrownBy { bpp().postProcessAfterInitialization(plain, "dataSource") }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("DataSource")
            .hasMessageNotContaining("sslmode=disable")
    }

    private fun bpp() = LambdaDataSourceConfiguration.lambdaDataSourceVerifier()
}
