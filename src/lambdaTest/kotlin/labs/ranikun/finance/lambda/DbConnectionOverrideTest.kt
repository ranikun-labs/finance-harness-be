package labs.ranikun.finance.lambda

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor
import org.springframework.boot.support.SpringApplicationJsonEnvironmentPostProcessor
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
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

    /**
     * 실제로 묶인 application.yml·application-lambda.yml을 Spring Boot 설정 로더로 읽어 시작 검사가 통과하는지 본다(RPL-636).
     * 속성 출처 이름을 흉내 내지 않는다. 앱 기본값이 거절 목록에 걸리면 이 시험이 실패한다.
     */
    @Test
    fun packagedConfigurationPassesStartupCheck() {
        val env = packagedEnvironment()
        // 전제: 두 파일이 모두 읽혔고, 공통 설정의 기본값 true를 lambda 설정이 끈다.
        assertThat(env.propertySources.mapNotNull { it.getProperty("spring.flyway.enabled")?.toString() })
            .contains("true", "false")
        assertThat(env.getProperty("spring.jpa.properties.hibernate.jdbc.time_zone")).isEqualTo("UTC")

        run(env)

        assertThat(env.getProperty("spring.flyway.enabled")).isEqualTo("false")
        assertThat(env.getProperty("spring.datasource.url")).isEqualTo(
            "$plainUrl?sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem",
        )
    }

    /** 묶인 설정 위에 실제 외부 입력 경로로 Flyway를 켜거나 별도 연결을 넣으면 거절한다. */
    @Test
    fun externalFlywayOverridesOnPackagedConfigurationAreRejected() {
        val otherUrl = "jdbc:postgresql://db.example.internal:5432/finance?sslmode=disable"
        assertRejectsEnv(packagedEnvironment(environmentVariables = mapOf("SPRING_FLYWAY_ENABLED" to "true")), "SPRING_FLYWAY_ENABLED")
        assertRejectsEnv(packagedEnvironment(environmentVariables = mapOf("SPRING_FLYWAY_URL" to otherUrl)), "SPRING_FLYWAY_URL")
        assertRejectsEnv(packagedEnvironment(systemProperties = mapOf("spring.flyway.enabled" to "true")), "spring.flyway.enabled")
        assertRejectsEnv(packagedEnvironment(systemProperties = mapOf("spring.flyway.url" to otherUrl)), "spring.flyway.url")
        for ((json, name) in mapOf(
            """{"spring":{"flyway":{"enabled":true}}}""" to "spring.flyway.enabled",
            """{"spring":{"flyway":{"url":"$otherUrl"}}}""" to "spring.flyway.url",
        )) {
            assertRejectsEnv(packagedEnvironment(environmentVariables = mapOf("SPRING_APPLICATION_JSON" to json)), name)
        }
    }

    /** 별도 연결 키는 출처와 무관하게 거절한다. 설정 파일처럼 보이는 출처 이름도 예외가 아니다. */
    @Test
    fun separateConnectionKeysAreRejectedFromAnySource() {
        for (name in listOf("spring.flyway.url", "spring.flyway.user", "spring.flyway.password", "spring.flyway.driver-class-name",
            "spring.flyway.init-sqls", "spring.liquibase.url", "spring.liquibase.enabled")) {
            val env = lambdaEnvironment(mapOf(name to "true"), source = "applicationConfig: [classpath:/application.yml]")
            assertRejectsEnv(env, name)
        }
    }

    /** JPA 속성으로 앱 DataSource와 다른 연결을 만들 수 없다. */
    @Test
    fun jpaConnectionPropertiesAreRejected() {
        for (name in listOf(
            "spring.jpa.properties.jakarta.persistence.jdbc.url",
            "spring.jpa.properties.javax.persistence.jdbc.password",
            "spring.jpa.properties.jakarta.persistence.nonJtaDataSource",
            "spring.jpa.properties.hibernate.connection.url",
            "spring.jpa.properties.hibernate.connection.provider_class",
            "spring.jpa.properties[hibernate.connection.datasource]",
            "SPRING_JPA_PROPERTIES_HIBERNATE_CONNECTION_URL",
            "spring.jpa.properties.hibernate.jdbc.time_zone.url",
        )) {
            assertRejects(mapOf(name to "PLAIN-VALUE-XYZ"), name)
        }
    }

    /** 비밀 참조로도 Flyway·Liquibase·JPA 연결을 넣을 수 없다. */
    @Test
    fun secretReferenceNamingMigrationOrJpaConnectionIsRejected() {
        for (name in listOf("spring.flyway.enabled", "spring.flyway.url", "spring.liquibase.url",
            "spring.jpa.properties.jakarta.persistence.jdbc.url")) {
            val refs = defaultRefs.dropLast(1) + ""","$name":"$arnDb#password"}"""
            assertRejects(emptyMap(), name, refs = refs)
        }
    }

    /** connection-fetch=lazy는 DataSource를 프록시로 감싸 검사를 빠뜨리게 한다. 이름 자체를 거절한다(RPL-637). */
    @Test
    fun connectionFetchPropertyIsRejected() {
        assertRejects(mapOf("spring.datasource.connection-fetch" to "lazy"), "spring.datasource.connection-fetch")
    }

    @Test
    fun hikariCredentialsPropertyIsRejected() {
        assertRejects(mapOf("spring.datasource.hikari.credentials.username" to "x-value"), "spring.datasource.hikari.credentials.username")
    }

    @Test
    fun hikariCredentialsProviderClassNameIsRejected() {
        assertRejects(
            mapOf("spring.datasource.hikari.credentials-provider-class-name" to "x.Y"),
            "spring.datasource.hikari.credentials-provider-class-name",
        )
    }

    @Test
    fun gssEncModeInUrlIsRejected() {
        assertRejects(
            mapOf("spring.datasource.url" to "jdbc:postgresql://db.example.internal:5432/finance?gssEncMode=disable"),
            "connection address override",
        )
    }

    @Test
    fun serviceInUrlIsRejected() {
        assertRejects(
            mapOf("spring.datasource.url" to "jdbc:postgresql://db.example.internal:5432/finance?service=other"),
            "connection address override",
        )
    }

    /** `${X}`를 풀 수 없으면 Spring 원인 예외에 원문(ARN)이 들어 있다. 변수 이름만 남기고 원인 예외는 잇지 않는다. */
    @Test
    fun unresolvedPlaceholderInRefsNamesOnlyTheVariableAndHasNoCause() {
        val refs = """{"finance.auth.trusted-context.service-secret":"$arnTrusted${'$'}{MISSING_VAR_637}",""" +
            """"spring.datasource.password":"$arnDb#password"}"""
        val env = lambdaEnvironment(emptyMap(), refs = refs)
        assertThatThrownBy { run(env) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageContaining("MISSING_VAR_637")
            .hasMessageNotContaining(arnTrusted)
            .hasMessageNotContaining("arn:aws")
            .hasNoCause()
    }

    /** JSON 키가 속성 이름 형식이 아니면 키를 출력하지 않고 거절한다. */
    @Test
    fun refKeyThatIsNotAPropertyNameIsRejectedWithoutPrintingIt() {
        val refs = """{"not a property key!":"$arnTrusted",""" +
            """"finance.auth.trusted-context.service-secret":"$arnTrusted","spring.datasource.password":"$arnDb#password"}"""
        val env = lambdaEnvironment(emptyMap(), refs = refs)
        assertThatThrownBy { run(env) }
            .isInstanceOf(ProtectedValueException::class.java)
            .hasMessageNotContaining("not a property key!")
            .hasMessageNotContaining(arnTrusted)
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

    /** 실제 Boot 순서(환경변수·시스템 속성 → SPRING_APPLICATION_JSON → 설정 파일)로 lambda 환경을 만든다. */
    private fun packagedEnvironment(
        environmentVariables: Map<String, Any> = emptyMap(),
        systemProperties: Map<String, Any> = emptyMap(),
    ): StandardEnvironment {
        val env = StandardEnvironment()
        val variables = mapOf<String, Any>(
            ProtectedValueEnvironmentPostProcessor.REFS_VARIABLE to defaultRefs,
            "FINANCE_DB_URL" to plainUrl,
            "FINANCE_DB_USERNAME" to "fixture-user",
        ) + environmentVariables
        env.propertySources.replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables),
        )
        env.propertySources.replace(
            StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME,
            MapPropertySource(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME, systemProperties),
        )
        SpringApplicationJsonEnvironmentPostProcessor().postProcessEnvironment(env, SpringApplication())
        ConfigDataEnvironmentPostProcessor.applyTo(env, null, null, listOf("lambda"))
        return env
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
