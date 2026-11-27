package labs.ranikun.finance.generalanalysis.adapter

import com.sun.net.httpserver.HttpsExchange
import com.sun.net.httpserver.HttpServer
import labs.ranikun.finance.TestcontainersConfiguration
import labs.ranikun.finance.generalanalysis.application.*
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.*
import labs.ranikun.finance.journal.persistence.JdbcJournalReadStore
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val TEST_SECRET = "Synthetic-Trusted-Context-Only-Secret-2026"
private val bridgeJson = JsonMapper.builder().build()
private fun response(exchange: com.sun.net.httpserver.HttpExchange, status: Int, bytes: ByteArray = ByteArray(0)) {
    exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) } else exchange.close()
}

class SyntheticSwitchableExecution : GeneralAnalysisExecutionPort {
    lateinit var delegate: GeneralAnalysisExecutionPort
    val dispatches = AtomicInteger()
    override fun execute(input: GeneralAnalysisExecutionInput): GeneralAnalysisExecutionResult {
        dispatches.incrementAndGet()
        return delegate.execute(input)
    }
}
class SyntheticCountingJournalRead(private val delegate: JdbcJournalReadStore) : JournalReadStore {
    val reads = AtomicInteger()
    override fun findDetail(owner: IdentityUserId, journalId: UUID): JournalDetailRecord? {
        reads.incrementAndGet(); return delegate.findDetail(owner, journalId)
    }
    override fun findStudyOpenQuestions(owner: IdentityUserId, journalId: UUID) = delegate.findStudyOpenQuestions(owner, journalId)
    override fun findList(owner: IdentityUserId, cursor: JournalCursor?, limitPlusOne: Int, type: String?) = delegate.findList(owner, cursor, limitPlusOne, type)
}
@TestConfiguration(proxyBeanMethods = false)
class SyntheticSpringBrowserConfiguration {
    @Bean @Primary fun syntheticSwitchableExecution() = SyntheticSwitchableExecution()
    @Bean @Primary fun syntheticCountingJournalRead(delegate: JdbcJournalReadStore) = SyntheticCountingJournalRead(delegate)
    @Bean fun syntheticJournalDataPermission() = JournalReviewDataPermissionPort { owner, _, _, _ -> owner.value == "synthetic-owner" }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "server.address=127.0.0.1", "management.server.address=127.0.0.1", "management.endpoint.health.validate-group-membership=false",
    "finance.auth.mode=trusted-context", "finance.auth.trusted-context.service-secret=$TEST_SECRET",
    "finance.synthetic-journal-review.enabled=true",
])
@ActiveProfiles("test", "finance-trusted-context-reference", "synthetic-journal-spring")
@Import(TestcontainersConfiguration::class, SyntheticSpringBrowserConfiguration::class, SyntheticSpringJournalController::class)
class SyntheticSpringBrowserTest {
    @LocalServerPort private var springPort = 0
    @Autowired private lateinit var execution: SyntheticSwitchableExecution
    @Autowired private lateinit var reads: SyntheticCountingJournalRead
    @Autowired private lateinit var jdbc: JdbcTemplate
    private val normalHttp = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    private fun trusted(builder: HttpRequest.Builder, subject: String): HttpRequest.Builder = builder
        .header("X-Finance-Context-Version", "1").header("X-Finance-Service-Id", "gateway-app")
        .header("X-Finance-Service-Secret", TEST_SECRET).header("X-Finance-Audience", "finance-journal")
        .header("X-Finance-Subject", Base64.getUrlEncoder().withoutPadding().encodeToString(subject.toByteArray()))

    @Test fun `real Spring owned Journal and mTLS review in synthetic browser`() {
        val directory = Files.createTempDirectory("synthetic-spring-journal-")
        try {
            generateCertificates(directory)
            val trust = java.security.KeyStore.getInstance("PKCS12").apply { load(null, "synthetic".toCharArray()) }
            val ca = Files.newInputStream(directory.resolve("ca.crt")).use { java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(it) }
            trust.setCertificateEntry("synthetic-ca", ca)
            Files.newOutputStream(directory.resolve("trust.p12")).use { trust.store(it, "synthetic".toCharArray()) }
            val registry = JournalEvidenceRegistry()
            val callbackReads = AtomicInteger()
            val callback = tlsServer(tlsContext(directory, "finance"))
            callback.createContext("/resolve") { exchange ->
                val peer = (exchange as HttpsExchange).sslSession.peerPrincipal.name
                if (peer != "CN=platform" || exchange.requestHeaders.getFirst("X-Synthetic-Operation") != "journal-snapshot-read") response(exchange, 403)
                else {
                    callbackReads.incrementAndGet()
                    val ref = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                    val binding = registry.resolve(ref)
                    if (binding == null) response(exchange, 404) else {
                        val out = bridgeJson.createObjectNode(); out.put("request", binding.requestId.toString()); out.put("journal", "journal:${binding.journalId}"); out.put("revision", binding.revision)
                        out.putArray("fields").also { a -> binding.allowedFields.forEach(a::add) }
                        response(exchange, 200, bridgeJson.writeValueAsBytes(out))
                    }
                }
            }
            callback.start()
            val platformClasspath = Files.readString(java.nio.file.Path.of(requireNotNull(System.getenv("PLATFORM_SYNTHETIC_CLASSPATH_FILE")))).lineSequence()
                .single { it.startsWith("SYNTHETIC_CLASSPATH=") }.removePrefix("SYNTHETIC_CLASSPATH=")
            val child = ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-cp", platformClasspath, "com.ranikunlabs.platform.core.sharedai.SyntheticJournalPlatformServer").redirectError(ProcessBuilder.Redirect.INHERIT).start()
            val writer = child.outputStream.bufferedWriter()
            try {
            writer.write(directory.toString()); writer.newLine(); writer.write("https://127.0.0.1:${callback.address.port}/resolve"); writer.newLine(); writer.flush()
            val childOutput = child.inputStream.bufferedReader()
            val ready = java.util.concurrent.CompletableFuture.supplyAsync {
                childOutput.lineSequence().firstOrNull { it.startsWith("SYNTHETIC_PLATFORM_READY ") }
            }.get(30, TimeUnit.SECONDS)
            val endpoint = URI("https://127.0.0.1:${requireNotNull(ready).substringAfterLast(' ').toInt()}/internal/shared-ai/v1/executions")
            val tlsHttp = tlsClient(tlsContext(directory, "finance"))
            val wrongPeer = tlsClient(tlsContext(directory, "unprivileged"))
            val deniedRequest = HttpRequest.newBuilder(endpoint).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{" )).build()
            assertThat(wrongPeer.send(deniedRequest, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403)
            assertThat(callbackReads.get()).isZero()
            val codec = FinanceSharedAiHttpClient(URI("http://127.0.0.1:1"))
            val toWire = codec.javaClass.declaredMethods.single { it.name == "toWireRequest" }.also { it.isAccessible = true }
            val parse = codec.javaClass.declaredMethods.single { it.name == "parseOutcome" }.also { it.isAccessible = true }
            var oldReference: String? = null
            var injectStale = false
            val syntheticPort = object : SyntheticJournalEvidencePort {
                override val journalEvidenceRegistry = registry
                override fun execute(request: FinanceSharedAiRequest): FinanceSharedAiOutcome {
                    val body = bridgeJson.writeValueAsBytes(toWire.invoke(codec, request))
                    val message = HttpRequest.newBuilder(endpoint).header("X-Synthetic-Operation", "journal-review").header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
                    val result = tlsHttp.send(message, HttpResponse.BodyHandlers.ofString())
                    check(result.statusCode() == 200)
                    val current = request.context.resourceReferences.single { it.startsWith("snapshot:") }
                    val output = if (injectStale) {
                        val node = bridgeJson.readTree(result.body()) as tools.jackson.databind.node.ObjectNode
                        (node.get("evidence").get("items").get(0) as tools.jackson.databind.node.ObjectNode).putArray("sourceReferences").add(requireNotNull(oldReference))
                        bridgeJson.writeValueAsString(node)
                    } else result.body()
                    if (oldReference == null) oldReference = current
                    return parse.invoke(codec, output) as FinanceSharedAiOutcome
                }
            }
            execution.delegate = FinanceGeneralAnalysisExecutionAdapter(
                FinanceExecutionContextFactory { owner, refs, request -> FinanceSharedAiRequestContext("finance", "tenant:synthetic", refs, owner.value, request, null, null) }, syntheticPort,
            )
            val createBody = """{"type":"investment","assetName":"A기업","occurredAt":"2026-11-04T10:30:00.000","timeZone":"UTC","action":"buy","reasoning":"Synthetic note","emotion":"불안"}"""
            val created = normalHttp.send(trusted(HttpRequest.newBuilder(URI("http://127.0.0.1:$springPort/finance/journals")), "synthetic-owner")
                .header("Content-Type", "application/json").header("Idempotency-Key", "synthetic-spring-browser")
                .POST(HttpRequest.BodyPublishers.ofString(createBody)).build(), HttpResponse.BodyHandlers.ofString())
            assertThat(created.statusCode()).isEqualTo(201)
            val journalId = created.headers().firstValue("Location").orElseThrow().substringAfterLast('/')
            val actualGet = normalHttp.send(trusted(HttpRequest.newBuilder(URI("http://127.0.0.1:$springPort/finance/journals/$journalId")), "synthetic-owner").GET().build(), HttpResponse.BodyHandlers.ofString())
            assertThat(actualGet.statusCode()).isEqualTo(200)
            val revision = bridgeJson.readTree(actualGet.body()).get("revision").longValue()
            val journalBefore = jdbc.queryForMap("SELECT * FROM journals WHERE id = ?", UUID.fromString(journalId))
            val investmentBefore = jdbc.queryForMap("SELECT * FROM investment_journals WHERE journal_id = ?", UUID.fromString(journalId))
            val reviewsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM journal_retrospectives", Int::class.java)
            reads.reads.set(0); execution.dispatches.set(0)
            val ownerToken = UUID.randomUUID().toString(); val foreignToken = UUID.randomUUID().toString()
            val unauthorized = AtomicInteger(); val unauthorizedReads = AtomicInteger(-1); val unauthorizedDispatch = AtomicInteger(-1)
            val gateway = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            gateway.createContext("/finance/journals") { exchange ->
                val bearer = exchange.requestHeaders.getFirst("Authorization")
                val subject = when (bearer) { "Bearer $ownerToken" -> "synthetic-owner"; "Bearer $foreignToken" -> "synthetic-foreign"; else -> null }
                if (subject == null) {
                    unauthorized.incrementAndGet(); unauthorizedReads.set(reads.reads.get()); unauthorizedDispatch.set(execution.dispatches.get()); response(exchange, 401)
                } else {
                    val target = URI("http://127.0.0.1:$springPort${exchange.requestURI}")
                    val outbound = trusted(HttpRequest.newBuilder(target), subject)
                    exchange.requestHeaders.getFirst("X-Synthetic-Journal-Revision")?.let { outbound.header("X-Synthetic-Journal-Revision", it) }
                    val req = if (exchange.requestMethod == "GET") outbound.GET().build() else outbound.POST(HttpRequest.BodyPublishers.noBody()).build()
                    val result = normalHttp.send(req, HttpResponse.BodyHandlers.ofByteArray())
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    response(exchange, result.statusCode(), result.body())
                }
            }
            gateway.start()
            try {
                val browser = ProcessBuilder(requireNotNull(System.getenv("FINANCE_SYNTHETIC_UI_NODE")), "integration-fixtures/synthetic-journal-ai-browser.mjs")
                    .directory(java.io.File(requireNotNull(System.getenv("FINANCE_SYNTHETIC_UI_DIR")))).redirectErrorStream(true)
                browser.environment()["SYNTHETIC_UI_TOKEN"] = ownerToken
                browser.environment()["SYNTHETIC_UI_FOREIGN_TOKEN"] = foreignToken
                browser.environment()["SYNTHETIC_UI_BACKEND"] = "http://127.0.0.1:${gateway.address.port}"
                browser.environment()["SYNTHETIC_UI_JOURNAL_ID"] = journalId
                browser.environment()["SYNTHETIC_UI_REVISION"] = revision.toString()
                browser.environment()["SYNTHETIC_UI_SCREENSHOT"] = requireNotNull(System.getenv("FINANCE_SYNTHETIC_UI_SCREENSHOT"))
                val process = browser.start(); check(process.waitFor(50, TimeUnit.SECONDS)) { process.destroyForcibly(); "Synthetic browser timeout" }
                val output = process.inputStream.bufferedReader().readText(); check(process.exitValue() == 0) { output }; println(output.trim())
                assertThat(unauthorized.get()).isEqualTo(1); assertThat(unauthorizedReads.get()).isZero(); assertThat(unauthorizedDispatch.get()).isZero()
                assertThat(execution.dispatches.get()).isEqualTo(1); assertThat(callbackReads.get()).isEqualTo(1)
                assertThat(registry.resolve(requireNotNull(oldReference))).isNull()
                injectStale = true
                val staleEvidence = normalHttp.send(trusted(HttpRequest.newBuilder(URI("http://127.0.0.1:$springPort/finance/journals/$journalId/synthetic-ai-review")), "synthetic-owner")
                    .header("X-Synthetic-Journal-Revision", revision.toString()).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
                assertThat(staleEvidence.statusCode()).isEqualTo(503)
                assertThat(staleEvidence.body()).doesNotContain("A기업", "Synthetic note")
                assertThat(execution.dispatches.get()).isEqualTo(2); assertThat(callbackReads.get()).isEqualTo(2)
                println("synthetic platform gate: unauthorized peer 403 PASS; stale source rejected PASS")
                assertThat(jdbc.queryForMap("SELECT * FROM journals WHERE id = ?", UUID.fromString(journalId))).isEqualTo(journalBefore)
                assertThat(jdbc.queryForMap("SELECT * FROM investment_journals WHERE journal_id = ?", UUID.fromString(journalId))).isEqualTo(investmentBefore)
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM journal_retrospectives", Int::class.java)).isEqualTo(reviewsBefore)
            } finally { gateway.stop(0) }
            } finally {
                runCatching { writer.write("stop\n"); writer.flush(); writer.close() }
                if (!child.waitFor(5, TimeUnit.SECONDS)) child.destroyForcibly()
                callback.stop(0)
            }
        } finally { directory.toFile().deleteRecursively() }
    }
}
