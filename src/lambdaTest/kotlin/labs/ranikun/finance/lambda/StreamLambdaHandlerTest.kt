package labs.ranikun.finance.lambda

import com.amazonaws.services.lambda.runtime.Context
import labs.ranikun.finance.FinanceHarnessBeApplication
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.sql.DriverManager
import javax.sql.DataSource
import java.sql.SQLException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

/**
 * API Gateway 프록시 이벤트로 Lambda 핸들러를 직접 호출한다(RPL-637).
 *
 * PostgreSQL 은 Testcontainers 로 띄운다(Docker 필요). Lambda 프로필은 Flyway 를 실행하지 않으므로
 * 이 시험이 시작 전에 같은 마이그레이션을 직접 적용한다. 핸들러 컨텍스트는 JVM 당 한 번만 뜨므로
 * 모든 시험이 같은 환경 값을 본다. 아래 값은 모두 시험용 자리값이며 비밀값이 아니다.
 */
class StreamLambdaHandlerTest {

    private val json: JsonMapper = JsonMapper.builder().build()

    @Test
    fun managementHttpIsOffSoNoStatusOrMetricsAreServedThroughTheLambdaProxy() {
        // lambda 프로필은 관리 포트를 -1(DISABLED)로 둔다(LambdaManagementConfigTest 와 짝).
        // 관리 경로는 공개 경로가 아니므로 신원 봉투 검사에서 먼저 거절된다(RPL-645, deny-by-default). 상태·지표는 어디서도 나오지 않는다.
        for (path in listOf("/actuator/health", "/actuator/health/liveness", "/actuator/prometheus", "/actuator/info", "/no-such-route")) {
            val response = invoke(event("GET", path))
            assertThat(response.status()).describedAs(path).isEqualTo(403)
            assertThat(response.errorCode()).describedAs(path).isEqualTo("untrusted_finance_context")
            assertThat(response.body()).describedAs(path)
                .doesNotContain("\"status\"").doesNotContain("jvm_").doesNotContain("\"components\"")
        }
    }

    @Test
    fun startupAndDatabaseAreProvedByAnAuthenticatedBusinessRequest() {
        // 관리 상태 경로가 꺼져 있으므로, 기동과 DB 연결은 실제 업무 요청(쓰기 뒤 읽기 + 목록)으로 증명한다.
        // 이 시험의 createAndReadJournalKeepsTheRestContract 가 같은 증명을 한다(DB 기록 생성 → 상세 → 목록).
        val subject = encodedSubject("lambda-startup-probe")
        val created = invoke(
            event(
                "POST", "/finance/journals",
                headers = trustedHeaders(subject) + mapOf("Idempotency-Key" to "lambda-probe-" + UUID.randomUUID()),
                body = journalBody("startup probe"),
            ),
        )
        assertThat(created.status()).describedAs("create error code=" + created.errorCode()).isEqualTo(201)
        val listed = invoke(event("GET", "/finance/journals", headers = trustedHeaders(subject)))
        assertThat(listed.status()).isEqualTo(200)
        assertThat(json.readTree(listed.body()).get("items").size()).isGreaterThanOrEqualTo(1)
    }

    @Test
    fun createAndReadJournalKeepsTheRestContract() {
        val subject = encodedSubject("lambda-user-a")
        val key = "lambda-" + UUID.randomUUID()
        val body = journalBody("한글 본문 확인 — 쿼리·헤더 보존")

        val created = invoke(
            event(
                "POST", "/finance/journals",
                headers = trustedHeaders(subject) + mapOf("Idempotency-Key" to key, "X-Request-ID" to "lambda-req-1"),
                body = body,
            ),
        )
        assertThat(created.status()).describedAs("create error code=" + created.errorCode()).isEqualTo(201)
        val location = requireNotNull(created.header("Location")) { "Location header missing on 201" }
        assertThat(location).startsWith("/finance/journals/")
        assertThat(created.header("X-Request-ID")).isEqualTo("lambda-req-1")

        // 같은 Idempotency-Key 재요청은 같은 Location 과 같은 본문을 돌려준다(멱등 계약).
        val replay = invoke(
            event(
                "POST", "/finance/journals",
                headers = trustedHeaders(subject) + mapOf("Idempotency-Key" to key),
                body = body,
            ),
        )
        assertThat(replay.status()).isEqualTo(201)
        assertThat(replay.header("Location")).isEqualTo(location)
        assertThat(replay.body()).isEqualTo(created.body())

        val detail = invoke(event("GET", location, headers = trustedHeaders(subject)))
        assertThat(detail.status()).isEqualTo(200)
        assertThat(detail.body()).contains("한글 본문 확인 — 쿼리·헤더 보존")

        // 쿼리 문자열이 핸들러까지 전달되는지 확인한다.
        val listed = invoke(
            event(
                "GET", "/finance/journals",
                headers = trustedHeaders(subject),
                query = mapOf("limit" to "1"),
            ),
        )
        assertThat(listed.status()).isEqualTo(200)
        assertThat(json.readTree(listed.body()).get("items").size()).isEqualTo(1)

        // 다른 사용자는 이 저널을 볼 수 없다(404, 기존 계약과 같음).
        val otherUser = invoke(event("GET", location, headers = trustedHeaders(encodedSubject("lambda-user-b"))))
        assertThat(otherUser.status()).isEqualTo(404)
    }

    @Test
    fun sameEventShapeAcceptsTheConfiguredSecretAndRejectsAWrongOne() {
        // 같은 이벤트 형태(headers + multiValueHeaders)에서 비밀값만 다를 때 결과가 갈리는지 확인한다.
        // 이전 시험은 헤더가 읽히지 않아 403이었으므로, 이 짝이 있어야 거절의 이유가 비밀값인지 증명된다.
        val subject = encodedSubject("lambda-user-a")
        val accepted = invoke(
            event(
                "POST", "/finance/journals",
                headers = trustedHeaders(subject) + mapOf("Idempotency-Key" to "lambda-pair-" + UUID.randomUUID()),
                body = journalBody("pair accepted"),
            ),
        )
        assertThat(accepted.status()).describedAs("accepted, error code=" + accepted.errorCode()).isEqualTo(201)

        val rejected = invoke(
            event(
                "POST", "/finance/journals",
                headers = trustedHeaders(subject) +
                    mapOf("X-Finance-Service-Secret" to "wrong-public-dummy-value-that-is-not-the-configured-one") +
                    mapOf("Idempotency-Key" to "lambda-pair-" + UUID.randomUUID()),
                body = journalBody("pair rejected"),
            ),
        )
        assertThat(rejected.status()).isEqualTo(403)
        assertThat(rejected.errorCode()).isEqualTo("untrusted_finance_context")
    }

    @Test
    fun untrustedEnvelopeShapesAreRejectedFailClosed() {
        val subject = encodedSubject("lambda-user-a")
        val cases = linkedMapOf<String, Map<String, Any?>>(
            "봉투 없음" to event("POST", "/finance/journals", body = journalBody("no envelope")),
            // 헤더는 있으나 multiValueHeaders가 없으면 필터가 값을 읽지 못하므로 닫힌 상태(403)여야 한다.
            "multiValueHeaders 없음" to event(
                "POST", "/finance/journals",
                headers = trustedHeaders(subject), body = journalBody("no multi"), omitMultiValue = true,
            ),
            // 같은 헤더가 두 번 오면 거절한다(getHeaders 개수 1 요구).
            "봉투 헤더 중복" to event(
                "POST", "/finance/journals",
                headers = trustedHeaders(subject),
                body = journalBody("duplicate"),
                multiValue = trustedHeaders(subject).mapValues { listOf(it.value) } +
                    mapOf("X-Finance-Subject" to listOf(subject, subject)),
            ),
            // 대소문자만 다른 같은 봉투 헤더 두 개(라이브러리가 합치기 전에 원본에서 거절, RPL-645).
            "봉투 헤더 대소문자 중복" to event(
                "POST", "/finance/journals",
                headers = trustedHeaders(subject),
                body = journalBody("case variant"),
                multiValue = trustedHeaders(subject).mapValues { listOf(it.value) } +
                    mapOf("x-finance-subject" to listOf(subject)),
            ),
            "금지 헤더 X-User-Id" to event(
                "POST", "/finance/journals",
                headers = trustedHeaders(subject) + mapOf("X-User-Id" to "other-user"),
                body = journalBody("forbidden header"),
            ),
            "알 수 없는 X-Finance 헤더" to event(
                "POST", "/finance/journals",
                headers = trustedHeaders(subject) + mapOf("X-Finance-Extra" to "unexpected"),
                body = journalBody("unknown finance header"),
            ),
        )
        for ((name, ev) in cases) {
            val response = invoke(ev)
            assertThat(response.status()).describedAs(name).isEqualTo(403)
            assertThat(response.errorCode()).describedAs(name).isEqualTo("untrusted_finance_context")
        }
    }

    // ----- helpers -------------------------------------------------------------------------

    private data class Response(val raw: JsonNode) {
        fun status(): Int = raw.get("statusCode").asInt()
        fun body(): String = raw.get("body")?.asString().orEmpty()
        /** 실패 원인 진단용: 응답 본문 전체 대신 오류 코드(code 필드)만 보인다. */
        fun errorCode(): String = runCatching { JsonMapper.builder().build().readTree(body()).get("code")?.asString() }
            .getOrNull() ?: "-"
        /** 응답 헤더 값. headers 에 없으면 multiValueHeaders 의 첫 값을 본다(API Gateway 응답은 두 맵을 모두 가질 수 있다). */
        fun header(name: String): String? {
            raw.get("headers")?.properties()?.firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.let { return it.value.asString() }
            return raw.get("multiValueHeaders")?.properties()
                ?.firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.value?.let { if (it.isArray && it.size() > 0) it.get(0).asString() else null }
        }
    }

    private fun invoke(event: Map<String, Any?>): Response {
        val input = json.writeValueAsString(event).toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream()
        StreamLambdaHandler().handleRequest(ByteArrayInputStream(input), out, context())
        return Response(json.readTree(out.toString(StandardCharsets.UTF_8)))
    }

    /**
     * API Gateway REST(payload 1.0) 이벤트 모양을 만든다. 실제 API Gateway 는 headers 와 multiValueHeaders 를 함께 보내므로
     * 기본값은 두 값을 같이 넣는다. 라이브러리는 multiValueHeaders 만 읽으므로(RPL-637 확인) 이 짝이 빠지면 필터가 헤더를 못 읽는다.
     * multiValue 는 중복 값 같은 시험용 다중 값을, omitMultiValue 는 multiValueHeaders 가 없는 이벤트를 만든다.
     */
    private fun event(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        query: Map<String, String>? = null,
        body: String? = null,
        multiValue: Map<String, List<String>>? = null,
        omitMultiValue: Boolean = false,
    ): Map<String, Any?> {
        val event = linkedMapOf<String, Any?>(
            "resource" to "/{proxy+}",
            "path" to path.substringBefore('?'),
            "httpMethod" to method,
            "headers" to headers,
            "queryStringParameters" to query,
            "multiValueQueryStringParameters" to query?.mapValues { listOf(it.value) },
            "requestContext" to mapOf("identity" to mapOf("sourceIp" to "203.0.113.10")),
            "body" to body,
            "isBase64Encoded" to false,
        )
        if (!omitMultiValue) {
            event["multiValueHeaders"] = multiValue ?: headers.mapValues { listOf(it.value) }
        }
        return event
    }

    private fun trustedHeaders(subject: String): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "X-Finance-Context-Version" to "1",
        "X-Finance-Service-Id" to "gateway-app",
        "X-Finance-Service-Secret" to FIXTURE_SECRET,
        "X-Finance-Audience" to "finance-journal",
        "X-Finance-Subject" to subject,
    )

    private fun encodedSubject(subject: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(subject.toByteArray(StandardCharsets.UTF_8))

    private fun journalBody(reasoning: String): String = json.writeValueAsString(
        linkedMapOf(
            "type" to "investment",
            "assetName" to "ETF",
            "occurredAt" to "2026-08-12T14:30:15.123",
            "timeZone" to "Asia/Seoul",
            "action" to "buy",
            "reasoning" to reasoning,
        ),
    )

    private fun context(): Context = Proxy.newProxyInstance(
        Context::class.java.classLoader,
        arrayOf(Context::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getAwsRequestId" -> "lambda-test-request"
            "getRemainingTimeInMillis", "getMemoryLimitInMB" -> 1024
            else -> null
        }
    } as Context

    /** DB 연결이 verify-full로 TLS를 실제로 쓰는지 서버 쪽 기록으로 확인한다(RPL-637 TLS 시험). */
    @Test
    fun databaseConnectionIsTlsVerifiedWithTheTestCa() {
        DriverManager.getConnection(verifiedUrl(tls.caFile.toString()), postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("select ssl from pg_stat_ssl where pid = pg_backend_pid()").use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getBoolean(1)).describedAs("TLS session on server").isTrue()
                }
            }
        }
    }

    /** verify-full의 실제 거절 증거: 서버 인증서가 다른 CA로 서명됐으면 연결이 실패한다. */
    @Test
    fun verifyFullRejectsServerCertificateSignedByAnotherCa() {
        assertThatThrownBy {
            DriverManager.getConnection(verifiedUrl(tls.wrongCaFile.toString()), postgres.username, postgres.password).close()
        }.isInstanceOf(SQLException::class.java)
    }

    /**
     * F3(RPL-637 검수): 앱 컨텍스트의 실제 DataSource 연결이 TLS(pg_stat_ssl.ssl=true)로 열리고,
     * 최종 검사 빈(lambdaDataSourceVerifier)이 lambda 프로필에서 등록되는지 확인한다. 웹 서버는 띄우지 않는다.
     */
    @Test
    fun appDataSourceConnectsOverTlsAndFinalCheckBeanIsRegistered() {
        val context = SpringApplicationBuilder(FinanceHarnessBeApplication::class.java)
            .profiles("lambda")
            .web(WebApplicationType.NONE)
            .run()
        try {
            assertThat(context.containsBean("lambdaDataSourceVerifier")).describedAs("final check bean").isTrue()
            val dataSource = context.getBean(DataSource::class.java)
            dataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("select ssl from pg_stat_ssl where pid = pg_backend_pid()").use { rows ->
                        assertThat(rows.next()).isTrue()
                        assertThat(rows.getBoolean(1)).describedAs("app pool connection uses TLS").isTrue()
                    }
                }
            }
        } finally {
            context.close()
        }
    }

    private fun verifiedUrl(caPath: String): String =
        postgres.jdbcUrl.substringBefore('?') + "?sslmode=verify-full&sslrootcert=" + caPath

    companion object {
        private const val FIXTURE_SECRET = "lambda-fixture-caller-value-0123456789-abcdef"

        /** 시험 CA와 서버 인증서는 실행마다 임시 폴더에 만든다(저장소에 키를 두지 않는다). */
        private val tls: TestTlsFixture = TestTlsFixture.create()

        /**
         * 시험 DB에 TLS를 켠다. 파일은 root로 복사한 뒤 postgres 사용자 소유·600으로 바꾸고, 기본 entrypoint로 서버를 띄운다.
         */
        private val postgres: PostgreSQLContainer = PostgreSQLContainer(DockerImageName.parse("postgres:18.4-alpine3.24"))
            .withDatabaseName("finance_db")
            .withCopyFileToContainer(MountableFile.forHostPath(tls.serverCert.toString()), "/ssl-src/server.crt")
            .withCopyFileToContainer(MountableFile.forHostPath(tls.serverKey.toString()), "/ssl-src/server.key")
            .withCommand("sh", "-c", TLS_START_COMMAND)

        init {
            // 핸들러 클래스(StreamLambdaHandler)는 이 블록보다 먼저 로드되지 않아야 한다. 아래 값이 컨텍스트 초기화 전에 있어야 한다.
            ProtectedValueEnvironmentPostProcessor.trustedCaPathForTests = tls.caFile.toString()
            postgres.start()
            Flyway.configure()
                .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            System.setProperty("FINANCE_DB_URL", postgres.jdbcUrl)
            System.setProperty("FINANCE_DB_USERNAME", postgres.username)
            // 비밀은 평문 환경변수가 아니라 참조 계약(APP_PROTECTED_VALUE_REFS)으로 넣는다. 읽기는 가짜 구현이 맡는다(RPL-637).
            System.setProperty(
                ProtectedValueEnvironmentPostProcessor.REFS_VARIABLE,
                """{"finance.auth.trusted-context.service-secret":"$ARN_TRUSTED",""" +
                    """"spring.datasource.password":"$ARN_DB#password"}""",
            )
            ProtectedValueEnvironmentPostProcessor.readerOverride = SecretStringReader { arn, _, _ ->
                when (arn) {
                    ARN_TRUSTED -> FIXTURE_SECRET
                    ARN_DB -> """{"password":"${postgres.password}"}"""
                    else -> null
                }
            }
        }

        private const val TLS_START_COMMAND =
            "cp /ssl-src/server.crt /ssl-src/server.key /tmp/ && " +
                "chown postgres:postgres /tmp/server.crt /tmp/server.key && chmod 600 /tmp/server.key && " +
                "exec docker-entrypoint.sh postgres -c ssl=on -c ssl_cert_file=/tmp/server.crt -c ssl_key_file=/tmp/server.key"

        private const val ARN_TRUSTED = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:test/trusted"
        private const val ARN_DB = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:test/db"
    }
}
