package labs.ranikun.finance.generalanalysis.adapter

import com.ranikunlabs.platform.sharedai.application.*
import com.ranikunlabs.platform.sharedai.core.*
import com.ranikunlabs.platform.sharedai.ports.*
import com.sun.net.httpserver.HttpServer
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

/** Child process test server. The secret and callback endpoint arrive only over inherited stdin. */
object SyntheticPlatformProcess {
    @JvmStatic fun main(args: Array<String>) {
        val config = mapper.readTree(System.`in`.bufferedReader().readLine())
        val secret = config.get("secret").stringValue()
        val callback = URI(config.get("callback").stringValue())
        val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
        val tool = SyntheticFinanceJournalProductTool { ref ->
            val request = HttpRequest.newBuilder(callback).header("Authorization", "Bearer $secret")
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
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/execute") { exchange ->
            if (exchange.requestHeaders.getFirst("Authorization") != "Bearer $secret") {
                // Do not access the request body on an unauthorized request.
                reply(exchange, 401)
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

class SeparateProcessBridgeTest {
    @Test fun `two processes use authenticated synthetic hops and discard stale evidence`() {
        val registry = JournalEvidenceRegistry()
        val secret = UUID.randomUUID().toString() + UUID.randomUUID().toString()
        val callbackReads = AtomicInteger()
        val resolvedRevisions = java.util.Collections.synchronizedList(mutableListOf<Long>())
        var currentRevision = 4L
        val owner = IdentityUserId("synthetic-owner")
        val journalId = UUID.fromString("43000000-0000-4000-8000-000000000001")
        val callback = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        callback.createContext("/resolve") { exchange ->
            if (exchange.requestHeaders.getFirst("Authorization") != "Bearer $secret") reply(exchange, 401)
            else {
                callbackReads.incrementAndGet()
                val ref = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                val binding = registry.resolve(ref)
                if (binding == null) reply(exchange, 404) else {
                    resolvedRevisions.add(binding.revision)
                    val out = mapper.createObjectNode(); out.put("request", binding.requestId.toString()); out.put("journal", "journal:${binding.journalId}"); out.put("revision", binding.revision)
                    out.putArray("fields").also { a -> binding.allowedFields.forEach(a::add) }
                    reply(exchange, 200, mapper.writeValueAsBytes(out))
                }
            }
        }
        callback.start()
        val callbackUri = URI("http://127.0.0.1:${callback.address.port}/resolve")
        val javaBinary = System.getProperty("java.home") + "/bin/java"
        val classpath = requireNotNull(System.getProperty("bridge.test.classpath"))
        val child = ProcessBuilder(javaBinary, "-cp", classpath, SyntheticPlatformProcess::class.java.name).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        assertThat(child.pid()).isNotEqualTo(ProcessHandle.current().pid())
        val writer = child.outputStream.bufferedWriter()
        val config = mapper.createObjectNode(); config.put("secret", secret); config.put("callback", callbackUri.toString())
        writer.write(mapper.writeValueAsString(config)); writer.newLine(); writer.flush()
        val line = child.inputStream.bufferedReader().readLine()
        val endpoint = URI("http://127.0.0.1:${line.toInt()}/execute")
        val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
        try {
            val unauthorized = HttpRequest.newBuilder(endpoint).POST(HttpRequest.BodyPublishers.ofString("synthetic untrusted body")).build()
            assertThat(http.send(unauthorized, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401)
            val callbackUnauthorized = HttpRequest.newBuilder(callbackUri).POST(HttpRequest.BodyPublishers.ofString("snapshot:unknown")).build()
            assertThat(http.send(callbackUnauthorized, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401)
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
                    val message = HttpRequest.newBuilder(endpoint).header("Authorization", "Bearer $secret").header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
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
                override fun findDetail(o: IdentityUserId, id: UUID): JournalDetailRecord? = if (o == owner && id == journalId) JournalDetailRecord(journalId, "investment", LocalDateTime.parse("2026-11-04T10:30:00"), "UTC", Instant.EPOCH, Instant.EPOCH, "A기업", "buy", "Synthetic note", "조급함", null, null, currentRevision) else null
                override fun findStudyOpenQuestions(owner: IdentityUserId, journalId: UUID) = emptyList<String>()
                override fun findList(owner: IdentityUserId, cursor: JournalCursor?, limitPlusOne: Int, type: String?) = emptyList<JournalListRecord>()
            }
            val service = JournalReviewApplicationService(identity, JournalReadApplicationService(identity, store), FinanceGeneralAnalysisPolicyGuard(), FinanceGeneralAnalysisExecutionAdapter(contextFactory, port), FinanceJournalReviewOutputValidator(FinanceGeneralAnalysisOutputValidator()), JournalReviewDataPermissionPort { _, _, _, _ -> true })
            val output = service.review(journalId)
            assertThat(output.summary).contains("A기업", "조급함"); assertThat(output.evidenceNote).contains("revision 4")
            assertThat(registry.resolve(requireNotNull(oldRef))).isNull()
            currentRevision = 5L
            injectStale = true
            assertThatThrownBy { service.review(journalId) }.isInstanceOf(JournalReviewUnavailableException::class.java)
            assertThat(callbackReads.get()).isEqualTo(2)
            assertThat(resolvedRevisions).containsExactly(4L, 5L)
        } finally {
            writer.write("stop\n"); writer.flush(); writer.close()
            if (!child.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) child.destroyForcibly()
            callback.stop(0)
        }
    }
}
