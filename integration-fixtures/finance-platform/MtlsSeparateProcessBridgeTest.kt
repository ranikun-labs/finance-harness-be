package labs.ranikun.finance.generalanalysis.adapter

import com.ranikunlabs.platform.sharedai.application.*
import com.ranikunlabs.platform.sharedai.core.*
import com.ranikunlabs.platform.sharedai.ports.*
import com.sun.net.httpserver.HttpsServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsParameters
import com.sun.net.httpserver.HttpsExchange
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.SSLContext
import java.nio.file.Files
import java.nio.file.Path
import labs.ranikun.finance.generalanalysis.application.*
import labs.ranikun.finance.identity.application.*
import labs.ranikun.finance.journal.adapter.FinanceJournalReviewOutputValidator
import labs.ranikun.finance.journal.application.*
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

private val mapper = JsonMapper.builder().build()
private fun reply(exchange: com.sun.net.httpserver.HttpExchange, status: Int, body: ByteArray = ByteArray(0)) {
    exchange.responseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
    if (body.isNotEmpty()) exchange.responseBody.use { it.write(body) } else exchange.close()
}

internal fun tlsContext(directory: Path, identity: String): SSLContext {
    val password = "synthetic".toCharArray()
    val keys = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(directory.resolve("$identity.p12")).use { load(it, password) } }
    val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
    val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
    val ca = Files.newInputStream(directory.resolve("ca.crt")).use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
    trust.setCertificateEntry("synthetic-ca", ca)
    val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
    return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, trustManagers.trustManagers, null) }
}

internal fun tlsServer(context: SSLContext): HttpsServer = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
    httpsConfigurator = object : HttpsConfigurator(context) {
        override fun configure(params: HttpsParameters) {
            val secure = sslContext.defaultSSLParameters
            secure.needClientAuth = true
            params.setSSLParameters(secure)
        }
    }
}

internal fun tlsClient(context: SSLContext): HttpClient {
    val parameters = javax.net.ssl.SSLParameters().apply { endpointIdentificationAlgorithm = "HTTPS" }
    return HttpClient.newBuilder().sslContext(context).sslParameters(parameters).connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER).build()
}

internal fun generateCertificates(directory: Path) {
    fun run(vararg args: String) {
        val process = ProcessBuilder(*args).directory(directory.toFile()).redirectErrorStream(true).start()
        process.inputStream.readBytes()
        check(process.waitFor() == 0) { "Synthetic certificate generation failed" }
    }
    Files.writeString(directory.resolve("leaf.ext"), "subjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth,clientAuth\n")
    fun ca(name: String) = run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", "$name.key", "-out", "$name.crt", "-days", "1", "-subj", "/CN=$name", "-addext", "basicConstraints=critical,CA:TRUE")
    ca("ca"); ca("other-ca")
    listOf("finance", "platform", "unprivileged", "wrong-ca").forEach { name ->
        val authority = if (name == "wrong-ca") "other-ca" else "ca"
        run("openssl", "req", "-newkey", "rsa:2048", "-nodes", "-keyout", "$name.key", "-out", "$name.csr", "-subj", "/CN=$name")
        run("openssl", "x509", "-req", "-in", "$name.csr", "-CA", "$authority.crt", "-CAkey", "$authority.key", "-CAcreateserial", "-out", "$name.crt", "-days", "1", "-extfile", "leaf.ext")
        run("openssl", "pkcs12", "-export", "-inkey", "$name.key", "-in", "$name.crt", "-certfile", "$authority.crt", "-out", "$name.p12", "-passout", "pass:synthetic")
    }
}

/** Child test process; only temporary synthetic certificate paths arrive over stdin. */
object MtlsPlatformProcess {
    @JvmStatic fun main(args: Array<String>) {
        val config = mapper.readTree(System.`in`.bufferedReader().readLine())
        val directory = Path.of(config.get("directory").stringValue())
        val callback = URI(config.get("callback").stringValue())
        val http = tlsClient(tlsContext(directory, "platform"))
        val tool = SyntheticFinanceJournalProductTool { ref ->
            val request = HttpRequest.newBuilder(callback).header("X-Synthetic-Operation", "journal-snapshot-read")
                .POST(HttpRequest.BodyPublishers.ofString(ref)).build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() != 200) null else mapper.readTree(response.body()).let { node ->
                SyntheticJournalSnapshot(ref, node.get("request").stringValue(), node.get("journal").stringValue(), node.get("revision").longValue(), node.get("fields").iterator().asSequence().map { it.stringValue() }.toSet())
            }
        }
        val interpretation = """{"summary":"Recorded facts: action field equals \"buy\".","observations":["User-provided reasoning: reasoning field equals \"Synthetic note\"."],"assumptions":["Possible assumptions: The Journal may omit context that could affect how its fields are understood."],"nextChecks":["Missing evidence/checks: No separately cited external source is attached to this Journal.","Neutral next question: Which Journal field would you like to clarify?"],"evidenceNote":"Evidence: Journal fields assetName, action, reasoning, emotion, occurredLocalAt, timeZone; Journal is the only source."}"""
        val handler = FinanceGeneralAnalysisSkillHandler(tool, ModelGateway { req ->
            ModelResult(req.executionReference, req.scope, "synthetic:model", "synthetic:model", interpretation, ModelUsage(4, 3, 7))
        }, ExecutionTelemetry { _, _, _ -> }, PortResultCorrelationValidator(), Clock.systemUTC())
        val server = tlsServer(tlsContext(directory, "platform"))
        server.createContext("/execute") { exchange ->
            val peer = (exchange as HttpsExchange).sslSession.peerPrincipal.name
            if (peer != "CN=finance" || exchange.requestHeaders.getFirst("X-Synthetic-Operation") != "journal-review") {
                // Certificate identity and operation are checked before accessing the request body.
                reply(exchange, 403)
            } else try {
                val root = mapper.readTree(exchange.requestBody.readBytes())
                val c = root.get("context"); val scopeNode = c.get("scope")
                val refs = scopeNode.get("resourceReferences").iterator().asSequence().map { it.stringValue() }.toSet()
                val scope = ExecutionScope(scopeNode.get("productReference").stringValue(), scopeNode.get("tenantReference").stringValue(), refs)
                val ctx = ExecutionContext(scope, c.get("principalReference").stringValue(), c.get("requestReference").stringValue(), "synthetic-execution:${UUID.randomUUID()}", c.get("correlationReference").stringValue())
                val result = handler.execute(ExecutionCommand(ctx, SkillId.FINANCE_GENERAL_ANALYSIS, root.get("query").stringValue())) as ExecutionResult.Success
                val out = mapper.createObjectNode(); out.put("outcome", "success"); out.put("executionReference", result.executionReference); out.put("interpretation", result.interpretation)
                out.putArray("warnings"); out.putObject("usage").apply { put("inputTokens",4); put("outputTokens",3); put("totalTokens",7) }
                val evidence = out.putObject("evidence"); val ec = evidence.putObject("context")
                ec.set("scope", scopeNode); ec.put("principalReference", ctx.principalReference); ec.put("requestReference", ctx.requestReference)
                ec.put("executionReference", ctx.executionReference); ec.put("correlationReference", ctx.correlationReference); ec.put("contextVersion", "1"); ec.putNull("authorityReference")
                val items = evidence.putArray("items")
                result.evidence.items.forEach { item -> items.addObject().apply {
                    put("evidenceId", item.evidenceId.value); put("kind", item.kind.name); putArray("sourceReferences").also { a -> item.sourceReferences.forEach(a::add) }
                    put("producerReference", item.producerReference); put("observedAt", item.observedAt.toString()); put("executionReference", item.executionReference)
                    set("scopeReference", scopeNode); put("schemaVersion", item.schemaVersion)
                } }
                reply(exchange, 200, mapper.writeValueAsBytes(out))
            } catch (_: Exception) { reply(exchange, 500) }
        }
        server.start()
        println(server.address.port); System.out.flush()
        System.`in`.bufferedReader().readLine()
        server.stop(0)
    }
}

class MtlsSeparateProcessBridgeTest {
    @Test fun `two processes use mutually authenticated TLS with service authorization and discard stale evidence`() {
        val registry = JournalEvidenceRegistry()
        val directory = Files.createTempDirectory("synthetic-journal-mtls-")
        try {
        generateCertificates(directory)
        val callbackReads = AtomicInteger()
        val journalReads = AtomicInteger()
        val resolvedRevisions = java.util.Collections.synchronizedList(mutableListOf<Long>())
        var currentRevision = 4L
        var permissionRevoked = false
        var revokeAfterResolve = false
        val owner = IdentityUserId("synthetic-owner")
        val journalId = UUID.fromString("43000000-0000-4000-8000-000000000001")
        val callback = tlsServer(tlsContext(directory, "finance"))
        callback.createContext("/resolve") { exchange ->
            val peer = (exchange as HttpsExchange).sslSession.peerPrincipal.name
            if (peer != "CN=platform" || exchange.requestHeaders.getFirst("X-Synthetic-Operation") != "journal-snapshot-read") reply(exchange, 403)
            else {
                callbackReads.incrementAndGet()
                val ref = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                val binding = registry.resolve(ref)
                if (binding == null) reply(exchange, 404) else {
                    resolvedRevisions.add(binding.revision)
                    if (revokeAfterResolve) permissionRevoked = true
                    val out = mapper.createObjectNode(); out.put("request", binding.requestId.toString()); out.put("journal", "journal:${binding.journalId}"); out.put("revision", binding.revision)
                    out.putArray("fields").also { a -> binding.allowedFields.forEach(a::add) }
                    reply(exchange, 200, mapper.writeValueAsBytes(out))
                }
            }
        }
        callback.start()
        val callbackUri = URI("https://127.0.0.1:${callback.address.port}/resolve")
        val javaBinary = System.getProperty("java.home") + "/bin/java"
        val classpath = requireNotNull(System.getProperty("bridge.test.classpath"))
        val child = ProcessBuilder(javaBinary, "-cp", classpath, MtlsPlatformProcess::class.java.name).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        assertThat(child.pid()).isNotEqualTo(ProcessHandle.current().pid())
        val writer = child.outputStream.bufferedWriter()
        val config = mapper.createObjectNode(); config.put("directory", directory.toString()); config.put("callback", callbackUri.toString())
        writer.write(mapper.writeValueAsString(config)); writer.newLine(); writer.flush()
        val line = child.inputStream.bufferedReader().readLine()
        val endpoint = URI("https://127.0.0.1:${line.toInt()}/execute")
        val http = tlsClient(tlsContext(directory, "finance"))
        try {
            val deniedClient = tlsClient(tlsContext(directory, "unprivileged"))
            val unauthorized = HttpRequest.newBuilder(endpoint).header("X-Synthetic-Operation", "journal-review").POST(HttpRequest.BodyPublishers.ofString("synthetic untrusted body")).build()
            assertThat(deniedClient.send(unauthorized, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403)
            val callbackUnauthorized = HttpRequest.newBuilder(callbackUri).header("X-Synthetic-Operation", "journal-snapshot-read").POST(HttpRequest.BodyPublishers.ofString("snapshot:unknown")).build()
            assertThat(deniedClient.send(callbackUnauthorized, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403)
            val noOperation = HttpRequest.newBuilder(endpoint).POST(HttpRequest.BodyPublishers.ofString("synthetic" )).build()
            assertThat(http.send(noOperation, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403)
            assertThat(callbackReads.get()).isZero()
            val hostnameMismatch = URI("https://localhost:${endpoint.port}/execute")
            val wrongHost = HttpRequest.newBuilder(hostnameMismatch).header("X-Synthetic-Operation", "journal-review").POST(HttpRequest.BodyPublishers.noBody()).build()
            assertThatThrownBy { http.send(wrongHost, HttpResponse.BodyHandlers.discarding()) }.isInstanceOf(java.io.IOException::class.java)
            val wrongCaClient = tlsClient(tlsContext(directory, "wrong-ca"))
            assertThatThrownBy { wrongCaClient.send(unauthorized, HttpResponse.BodyHandlers.discarding()) }.isInstanceOf(java.io.IOException::class.java)
            assertThatThrownBy { wrongCaClient.send(callbackUnauthorized, HttpResponse.BodyHandlers.discarding()) }.isInstanceOf(java.io.IOException::class.java)
            val platformClient = tlsClient(tlsContext(directory, "platform"))
            val callbackNoOperation = HttpRequest.newBuilder(callbackUri).POST(HttpRequest.BodyPublishers.ofString("synthetic")).build()
            assertThat(platformClient.send(callbackNoOperation, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403)
            assertThat(callbackReads.get()).isZero()
            val existingClient = FinanceSharedAiHttpClient(URI("http://127.0.0.1:1"))
            val toWire = existingClient.javaClass.declaredMethods.single { it.name == "toWireRequest" }.also { it.isAccessible = true }
            val parse = existingClient.javaClass.declaredMethods.single { it.name == "parseOutcome" }.also { it.isAccessible = true }
            var oldRef: String? = null
            var injectStale = false
            val port = object : SyntheticJournalEvidencePort {
                override val journalEvidenceRegistry = registry
                override fun execute(request: FinanceSharedAiRequest): FinanceSharedAiOutcome {
                    val current = request.context.resourceReferences.single { it.startsWith("snapshot:") }
                    val body = mapper.writeValueAsBytes(toWire.invoke(existingClient, request))
                    val message = HttpRequest.newBuilder(endpoint).header("X-Synthetic-Operation", "journal-review").header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
                    val response = http.send(message, HttpResponse.BodyHandlers.ofString())
                    check(response.statusCode() == 200)
                    val received = mapper.readTree(response.body())
                    val factNode = received.get("evidence").get("items").get(0)
                    val modelNode = received.get("evidence").get("items").get(1)
                    assertThat(factNode.get("sourceReferences").get(0).stringValue()).isEqualTo(current)
                    assertThat(modelNode.get("sourceReferences").get(0).stringValue()).isEqualTo(factNode.get("evidenceId").stringValue())
                    val output = if (injectStale) {
                        val node = mapper.readTree(response.body()) as ObjectNode
                        val fact = node.get("evidence").get("items").get(0) as ObjectNode
                        fact.putArray("sourceReferences").add(requireNotNull(oldRef))
                        mapper.writeValueAsString(node)
                    } else response.body()
                    if (oldRef == null) oldRef = current
                    return parse.invoke(existingClient, output) as FinanceSharedAiOutcome
                }
            }
            val contextFactory = FinanceExecutionContextFactory { o, refs, request -> FinanceSharedAiRequestContext("finance", "tenant:synthetic", refs, o.value, request, null, null) }
            val identity = object : CurrentUserPort { override fun currentUserId() = owner }
            val store = object : JournalReadStore {
                override fun findDetail(o: IdentityUserId, id: UUID): JournalDetailRecord? {
                    journalReads.incrementAndGet()
                    return if (!permissionRevoked && o == owner && id == journalId) JournalDetailRecord(journalId, "investment", LocalDateTime.parse("2026-11-04T10:30:00"), "UTC", Instant.EPOCH, Instant.EPOCH, "A기업", "buy", "Synthetic note", "불안", null, null, currentRevision) else null
                }
                override fun findStudyOpenQuestions(owner: IdentityUserId, journalId: UUID) = emptyList<String>()
                override fun findList(owner: IdentityUserId, cursor: JournalCursor?, limitPlusOne: Int, type: String?) = emptyList<JournalListRecord>()
            }
            val service = JournalReviewApplicationService(identity, JournalReadApplicationService(identity, store), FinanceGeneralAnalysisPolicyGuard(), FinanceGeneralAnalysisExecutionAdapter(contextFactory, port), FinanceJournalReviewOutputValidator(FinanceGeneralAnalysisOutputValidator()), JournalReviewDataPermissionPort { _, _, _, _ -> true })
            val uiDir = System.getenv("FINANCE_SYNTHETIC_UI_DIR")
            if (uiDir != null) {
                val token = UUID.randomUUID().toString() + UUID.randomUUID().toString()
                val denied = AtomicInteger(); val deniedReads = AtomicInteger(-1); val deniedDispatches = AtomicInteger(-1)
                val stale = AtomicInteger(); val staleReads = AtomicInteger(-1); val staleDispatches = AtomicInteger(-1)
                val uiServer = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
                uiServer.createContext("/finance/journals/") { exchange ->
                    val provided = exchange.requestHeaders.getFirst("Authorization") ?: ""
                    if (!java.security.MessageDigest.isEqual(provided.toByteArray(), "Bearer $token".toByteArray())) {
                        denied.incrementAndGet(); deniedReads.set(journalReads.get()); deniedDispatches.set(callbackReads.get()); reply(exchange, 401)
                    } else if (exchange.requestMethod != "POST" || exchange.requestURI.path != "/finance/journals/$journalId/synthetic-ai-review") {
                        reply(exchange, 404)
                    } else if (exchange.requestHeaders.getFirst("X-Synthetic-Journal-Revision") != currentRevision.toString()) {
                        stale.incrementAndGet(); staleReads.set(journalReads.get()); staleDispatches.set(callbackReads.get()); reply(exchange, 409)
                    } else try {
                        reply(exchange, 200, mapper.writeValueAsBytes(service.review(journalId)))
                    } catch (_: Exception) { reply(exchange, 503) }
                }
                uiServer.start()
                try {
                    val browser = ProcessBuilder(requireNotNull(System.getenv("FINANCE_SYNTHETIC_UI_NODE")), "integration-fixtures/synthetic-journal-ai-browser.mjs")
                        .directory(java.io.File(uiDir)).redirectErrorStream(true)
                    browser.environment()["SYNTHETIC_UI_TOKEN"] = token
                    browser.environment()["SYNTHETIC_UI_BACKEND"] = "http://127.0.0.1:${uiServer.address.port}"
                    browser.environment()["SYNTHETIC_UI_SCREENSHOT"] = requireNotNull(System.getenv("FINANCE_SYNTHETIC_UI_SCREENSHOT"))
                    val process = browser.start()
                    check(process.waitFor(50, java.util.concurrent.TimeUnit.SECONDS)) { process.destroyForcibly(); "Synthetic browser timeout" }
                    val outputText = process.inputStream.bufferedReader().readText()
                    check(process.exitValue() == 0) { "Synthetic browser failed: $outputText" }
                    println(outputText.trim())
                    assertThat(denied.get()).isEqualTo(1)
                    assertThat(deniedReads.get()).isZero()
                    assertThat(deniedDispatches.get()).isZero()
                    assertThat(callbackReads.get()).isEqualTo(1)
                    assertThat(stale.get()).isEqualTo(1)
                    assertThat(staleReads.get()).isEqualTo(2)
                    assertThat(staleDispatches.get()).isEqualTo(1)
                } finally { uiServer.stop(0) }
                // The independent test cases below start from a clean snapshot.
                callbackReads.set(0); journalReads.set(0); resolvedRevisions.clear()
            }
            val output = service.review(journalId)
            assertThat(output.summary).contains("A기업", "불안"); assertThat(output.evidenceNote).contains("revision 4")
            assertThat(registry.resolve(requireNotNull(oldRef))).isNull()
            currentRevision = 5L
            injectStale = true
            assertThatThrownBy { service.review(journalId) }.isInstanceOf(JournalReviewUnavailableException::class.java)
            injectStale = false
            revokeAfterResolve = true
            assertThatThrownBy { service.review(journalId) }.isInstanceOf(JournalReviewUnavailableException::class.java)
            assertThat(callbackReads.get()).isEqualTo(3)
            assertThat(resolvedRevisions).containsExactly(4L, 5L, 5L)
        } finally {
            writer.write("stop\n"); writer.flush(); writer.close()
            if (!child.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) child.destroyForcibly()
            callback.stop(0)
        }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
