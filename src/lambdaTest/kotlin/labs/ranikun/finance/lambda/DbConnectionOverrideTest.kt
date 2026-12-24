package labs.ranikun.finance.lambda

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import java.time.Duration

/**
 * DB 연결 우회 경로 시험(RPL-637 검수). Hikari 설정이 확정된 URL·비밀번호·TLS를 덮지 못하게 시작을 거절한다.
 * 가짜 비밀 읽기를 쓰므로 AWS와 Docker가 필요 없다. 이름·값은 오류 문구에 나오지 않아야 한다.
 */
class DbConnectionOverrideTest {

    private val arnTrusted = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:test/trusted"
    private val arnDb = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:test/db"
    private val trustedValue = "fixture-trusted-value-0123456789-abcdefghij"
    private val dbPassword = "fixture-db-password-zyxwvutsrq"
    private val plainUrl = "jdbc:postgresql://db.example.internal:5432/finance"
    private val defaultRefs =
        """{"finance.auth.trusted-context.service-secret":"$arnTrusted","spring.datasource.password":"$arnDb#password"}"""

    @Test
    fun hikariPasswordFromEnvironmentNameIsRejected() {
        assertRejects(mapOf("SPRING_DATASOURCE_HIKARI_PASSWORD" to "PLAIN-VALUE-XYZ"), "SPRING_DATASOURCE_HIKARI_PASSWORD")
    }

    @Test
    fun hikariJdbcUrlWithDisabledSslIsRejected() {
        // 실행 반례: hikari.jdbc-url이 URL을 덮고 sslmode=disable로 만들어져도 오류가 없었다.
        assertRejects(
            mapOf("spring.datasource.hikari.jdbc-url" to "jdbc:postgresql://db.example.internal:5432/finance?sslmode=disable"),
            "spring.datasource.hikari.jdbc-url",
        )
    }

    @Test
    fun hikariPasswordPropertyIsRejected() {
        assertRejects(mapOf("spring.datasource.hikari.password" to "PLAIN-VALUE-XYZ"), "spring.datasource.hikari.password")
    }

    @Test
    fun dataSourcePropertiesSslFactoryIsRejected() {
        // 실행 반례: URL이 verify-full이어도 NonValidatingFactory가 남아 검증을 끈다.
        assertRejects(
            mapOf("spring.datasource.hikari.data-source-properties.sslfactory" to "org.postgresql.ssl.NonValidatingFactory"),
            "spring.datasource.hikari.data-source-properties.sslfactory",
        )
    }

    @Test
    fun socketFactoryInUrlIsRejected() {
        assertRejects(
            mapOf("spring.datasource.url" to "jdbc:postgresql://db.example.internal:5432/finance?socketFactory=x.Y"),
            "SSL override",
        )
    }

    @Test
    fun dataSourcePropertiesSocketFactoryIsRejected() {
        assertRejects(
            mapOf("spring.datasource.hikari.data-source-properties.socketFactory" to "x.Y"),
            "spring.datasource.hikari.data-source-properties.socketFactory",
        )
    }

    @Test
    fun environmentNameOfSslFactoryIsRejected() {
        assertRejects(
            mapOf("SPRING_DATASOURCE_HIKARI_DATA_SOURCE_PROPERTIES_SSLFACTORY" to "org.postgresql.ssl.NonValidatingFactory"),
            "SPRING_DATASOURCE_HIKARI_DATA_SOURCE_PROPERTIES_SSLFACTORY",
        )
    }

    @Test
    fun springApplicationJsonCarryingHikariPasswordIsRejected() {
        val env = lambdaEnvironment(
            mapOf("spring.datasource.hikari.password" to "PLAIN-VALUE-XYZ"),
            source = "spring.application.json",
        )
        assertRejectsEnv(env, "spring.datasource.hikari.password")
    }

    @Test
    fun secretReferenceNamingHikariOverrideIsRejected() {
        val refs = """{"finance.auth.trusted-context.service-secret":"$arnTrusted",""" +
            """"spring.datasource.password":"$arnDb#password",""" +
            """"spring.datasource.hikari.jdbc-url":"$arnDb#password"}"""
        assertRejects(emptyMap(), "spring.datasource.hikari.jdbc-url", refs = refs)
    }

    @Test
    fun topLevelDriverTypeAndXaOverridesAreRejected() {
        assertRejects(mapOf("SPRING_DATASOURCE_DRIVER_CLASS_NAME" to "org.h2.Driver"), "SPRING_DATASOURCE_DRIVER_CLASS_NAME")
        assertRejects(mapOf("spring.datasource.type" to "com.zaxxer.hikari.HikariDataSource"), "spring.datasource.type")
        assertRejects(mapOf("spring.datasource.xa.properties.url" to "x"), "spring.datasource.xa.properties.url")
    }

    @Test
    fun normalPoolSettingsAndVerifiedUrlStillPass() {
        val env = lambdaEnvironment(
            mapOf(
                "spring.datasource.hikari.maximum-pool-size" to "2",
                "spring.datasource.hikari.minimum-idle" to "0",
                "SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT" to "5000",
                "spring.datasource.hikari.data-source-properties.preparedStatementCacheQueries" to "0",
            ),
        )
        run(env)
        assertThat(env.getProperty("spring.datasource.url")).isEqualTo(
            "$plainUrl?sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem",
        )
    }

    /** 접속 주소의 이스케이프된 자리표시는 검사 뒤 다시 풀려 우회가 된다. 시작 때 거절한다(RPL-637 F1). */
    @Test
    fun escapedPlaceholderInDbUrlIsRejected() {
        assertRejects(
            mapOf("spring.datasource.url" to "jdbc:postgresql://db.example.internal:5432/finance?x=\\\${EVIL}"),
            "placeholder or escape",
        )
    }

    /** 비밀 값에 `${`가 있으면 Spring이 다시 풀 수 있으므로 값 자체는 쓰지 않고 속성 이름만 남기고 거절한다(RPL-637 F4). */
    @Test
    fun placeholderInSecretValueIsRejectedByNameOnly() {
        val env = lambdaEnvironment(emptyMap())
        val reader = SecretStringReader { arn, _, _ ->
            when (arn) {
                arnTrusted -> "fixture-${'$'}{EVIL}-0123456789-abcdefghij"
                arnDb -> """{"password":"$dbPassword"}"""
                else -> null
            }
        }
        assertThatThrownBy {
            ProtectedValueEnvironmentPostProcessor(readerFactory = { reader }, totalBudget = Duration.ofSeconds(5))
                .postProcessEnvironment(env, SpringApplication())
        }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("finance.auth.trusted-context.service-secret")
            .hasMessageContaining("placeholder syntax")
            .hasMessageNotContaining("EVIL")
            .hasMessageNotContaining("fixture")
    }

    /** Flyway·Liquibase로 별도 연결이나 마이그레이션을 켤 수 없다(RPL-637 F2). */
    @Test
    fun flywayEnabledTrueIsRejected() {
        assertRejects(mapOf("SPRING_FLYWAY_ENABLED" to "true"), "SPRING_FLYWAY_ENABLED")
    }

    @Test
    fun flywayUrlAndLiquibaseUrlAreRejected() {
        assertRejects(mapOf("spring.flyway.url" to "jdbc:postgresql://db.example.internal:5432/finance?sslmode=disable"), "spring.flyway.url")
        assertRejects(mapOf("SPRING_LIQUIBASE_URL" to "jdbc:postgresql://db.example.internal:5432/finance"), "SPRING_LIQUIBASE_URL")
    }

    @Test
    fun disabledFlywayAndLiquibaseSwitchesStillPass() {
        val env = lambdaEnvironment(mapOf("spring.flyway.enabled" to "false", "spring.liquibase.enabled" to "false"))
        run(env)
        assertThat(env.getProperty("spring.datasource.url")).isEqualTo(
            "$plainUrl?sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem",
        )
    }

    /** 패키지된 설정(main application.yml)의 flyway 기본값은 lambda 설정이 끄면 통과한다. 사용자 환경변수는 거절한다. */
    @Test
    fun packagedFlywayDefaultsPassWhenLambdaConfigDisablesIt() {
        val env = StandardEnvironment()
        env.setActiveProfiles("lambda")
        env.propertySources.addFirst(MapPropertySource("applicationConfig: [classpath:/application.yml]", mapOf(
            "spring.flyway.enabled" to "true",
            "spring.flyway.locations" to "classpath:db/migration",
        )))
        env.propertySources.addFirst(MapPropertySource("applicationConfig: [classpath:/application-lambda.yml]", mapOf(
            "spring.flyway.enabled" to "false",
        )))
        env.propertySources.addFirst(MapPropertySource("test-base-env", mapOf(
            ProtectedValueEnvironmentPostProcessor.REFS_VARIABLE to defaultRefs,
            "spring.datasource.url" to plainUrl,
        )))
        run(env)
        assertThat(env.getProperty("spring.datasource.url")).isEqualTo(
            "$plainUrl?sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem",
        )
    }

    // ----- helpers ---------------------------------------------------------------------------

    private fun assertRejects(extra: Map<String, Any>, nameInMessage: String, refs: String = defaultRefs) {
        val env = lambdaEnvironment(extra, refs = refs)
        assertRejectsEnv(env, nameInMessage)
    }

    private fun assertRejectsEnv(env: StandardEnvironment, nameInMessage: String) {
        assertThatThrownBy { run(env) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining(nameInMessage)
            .hasMessageNotContaining("PLAIN-VALUE-XYZ")
            .hasMessageNotContaining("sslmode=disable")
            .hasMessageNotContaining("NonValidatingFactory")
            .hasMessageNotContaining(dbPassword)
    }

    private fun run(env: StandardEnvironment) {
        ProtectedValueEnvironmentPostProcessor.readerOverride = SecretStringReader { arn, _, _ ->
            when (arn) {
                arnTrusted -> trustedValue
                arnDb -> """{"password":"$dbPassword"}"""
                else -> null
            }
        }
        try {
            ProtectedValueEnvironmentPostProcessor(totalBudget = Duration.ofSeconds(5)).postProcessEnvironment(env, SpringApplication())
        } finally {
            ProtectedValueEnvironmentPostProcessor.readerOverride = null
        }
    }

    private fun lambdaEnvironment(
        extra: Map<String, Any>,
        refs: String = defaultRefs,
        source: String = "test-env",
    ): StandardEnvironment {
        val env = StandardEnvironment()
        env.setActiveProfiles("lambda")
        val values = HashMap<String, Any>()
        values[ProtectedValueEnvironmentPostProcessor.REFS_VARIABLE] = refs
        values["spring.datasource.url"] = plainUrl
        env.propertySources.addFirst(MapPropertySource("test-base-env", values))
        env.propertySources.addFirst(MapPropertySource(source, extra))
        return env
    }
}
