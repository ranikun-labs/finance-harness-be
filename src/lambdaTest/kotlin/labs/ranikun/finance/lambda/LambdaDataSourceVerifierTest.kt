package labs.ranikun.finance.lambda

import com.zaxxer.hikari.HikariDataSource
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/**
 * 최종 DataSource 검사 시험(RPL-637 검수). 목록 검사를 거치지 않고 Hikari 객체를 직접 만든다.
 * 연결은 하지 않는다. 오류 문구에는 주소·값이 없어야 한다.
 */
class LambdaDataSourceVerifierTest {

    private val expected = "jdbc:postgresql://db.example.internal:5432/finance?sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem"

    private fun dataSource(url: String = expected): HikariDataSource = HikariDataSource().apply { jdbcUrl = url }

    @Test
    fun builtDataSourceWithTheFixedUrlAndNoOverridesPasses() {
        assertThatCode { LambdaDataSourceVerifier.verifyBuilt(dataSource(), expected) }.doesNotThrowAnyException()
    }

    @Test
    fun builtDataSourceWithAnotherUrlIsRejectedWithoutTheUrl() {
        // 목록 검사를 거치지 않은 직접 만든 객체: 주소가 확정 값과 다르면 연결 전에 멈춘다.
        assertThatThrownBy {
            LambdaDataSourceVerifier.verifyBuilt(dataSource("jdbc:postgresql://db.example.internal:5432/finance?sslmode=disable"), expected)
        }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("connection URL")
            .hasMessageNotContaining("sslmode=disable")
            .hasMessageNotContaining("db.example.internal")
    }

    @Test
    fun builtDataSourceWithSslFactoryPropertyIsRejected() {
        val ds = dataSource().apply { dataSourceProperties.setProperty("sslfactory", "org.postgresql.ssl.NonValidatingFactory") }
        assertThatThrownBy { LambdaDataSourceVerifier.verifyBuilt(ds, expected) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("sslfactory")
            .hasMessageNotContaining("NonValidatingFactory")
    }

    @Test
    fun builtDataSourceWithSocketFactoryPropertyIsRejected() {
        val ds = dataSource().apply { dataSourceProperties.setProperty("socketFactory", "x.Y") }
        assertThatThrownBy { LambdaDataSourceVerifier.verifyBuilt(ds, expected) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("socketFactory")
            .hasMessageNotContaining("x.Y")
    }

    @Test
    fun builtDataSourceWithDataSourceClassNameIsRejected() {
        val ds = dataSource().apply { dataSourceClassName = "org.postgresql.ds.PGSimpleDataSource" }
        assertThatThrownBy { LambdaDataSourceVerifier.verifyBuilt(ds, expected) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("dataSourceClassName")
    }

    @Test
    fun builtDataSourceWithJndiIsRejected() {
        val ds = dataSource().apply { dataSourceJNDI = "java:comp/env/jdbc/finance" }
        assertThatThrownBy { LambdaDataSourceVerifier.verifyBuilt(ds, expected) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("dataSourceJNDI")
            .hasMessageNotContaining("java:comp")
    }
}
