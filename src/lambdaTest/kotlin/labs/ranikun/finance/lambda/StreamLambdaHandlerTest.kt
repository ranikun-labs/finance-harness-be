package labs.ranikun.finance.lambda

import com.amazonaws.services.lambda.runtime.Context
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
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
        // lambda 프로필은 관리 포트를 -1(DISABLED)로 둔다. 관리 경로는 상태·지표 없이 404여야 한다(LambdaManagementConfigTest 와 짝).
        for (path in listOf("/actuator/health", "/actuator/health/liveness", "/actuator/prometheus", "/actuator/info")) {
            val response = invoke(event("GET", path))
            assertThat(response.status()).describedAs(path).isEqualTo(404)
            assertThat(response.body()).describedAs(path)
                .doesNotContain("\"status\"").doesNotContain("jvm_").doesNotContain("\"components\"")
        }
        assertThat(invoke(event("GET", "/no-such-route")).status()).isEqualTo(404)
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
    fun missingOrWrongTrustedEnvelopeIsRejectedWithTheSameCode() {
        val noEnvelope = invoke(event("POST", "/finance/journals", body = journalBody("no envelope")))
        assertThat(noEnvelope.status()).isEqualTo(403)
        assertThat(noEnvelope.body()).contains("untrusted_finance_context")

        val wrongSecret = invoke(
            event(
                "POST", "/finance/journals",
                headers = trustedHeaders(encodedSubject("lambda-user-a")) +
                    mapOf("X-Finance-Service-Secret" to "wrong-public-dummy-value-that-is-not-the-configured-one"),
                body = journalBody("wrong secret"),
            ),
        )
        assertThat(wrongSecret.status()).isEqualTo(403)
        assertThat(wrongSecret.body()).contains("untrusted_finance_context")
    }

    // ----- helpers -------------------------------------------------------------------------

    private data class Response(val raw: JsonNode) {
        fun status(): Int = raw.get("statusCode").asInt()
        fun body(): String = raw.get("body")?.asString().orEmpty()
        /** 실패 원인 진단용: 응답 본문 전체 대신 오류 코드(code 필드)만 보인다. */
        fun errorCode(): String = runCatching { JsonMapper.builder().build().readTree(body()).get("code")?.asString() }
            .getOrNull() ?: "-"
        fun header(name: String): String? {
            val headers = raw.get("headers") ?: return null
            return headers.properties().firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.asString()
        }
    }

    private fun invoke(event: Map<String, Any?>): Response {
        val input = json.writeValueAsString(event).toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream()
        StreamLambdaHandler().handleRequest(ByteArrayInputStream(input), out, context())
        return Response(json.readTree(out.toString(StandardCharsets.UTF_8)))
    }

    private fun event(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        query: Map<String, String>? = null,
        body: String? = null,
    ): Map<String, Any?> = linkedMapOf(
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

    companion object {
        private const val FIXTURE_SECRET = "lambda-fixture-caller-value-0123456789-abcdef"

        private val postgres: PostgreSQLContainer = PostgreSQLContainer(DockerImageName.parse("postgres:18.4-alpine3.24"))
            .withDatabaseName("finance_db")

        init {
            // 핸들러 클래스(StreamLambdaHandler)는 이 블록보다 먼저 로드되지 않아야 한다. 아래 값이 컨텍스트 초기화 전에 있어야 한다.
            postgres.start()
            Flyway.configure()
                .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            System.setProperty("FINANCE_DB_URL", postgres.jdbcUrl)
            System.setProperty("FINANCE_DB_USERNAME", postgres.username)
            System.setProperty("FINANCE_DB_PASSWORD", postgres.password)
            System.setProperty("FINANCE_TRUSTED_CONTEXT_SERVICE_SECRET", FIXTURE_SECRET)
        }
    }
}
