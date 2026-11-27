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
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Local synthetic integration only: both loopback servers and the resolver live in this test JVM. */
class SyntheticBridgeTest {
    private val mapper = JsonMapper.builder().build()
    @Test fun `selected journal reaches real shared ai handler through authenticated synthetic transport`() {
        val registry = JournalEvidenceRegistry()
        val secret = UUID.randomUUID().toString()
        val accepted = AtomicInteger()
        val denied = AtomicInteger()
        var tamperSource = false
        val owner = IdentityUserId("synthetic-owner")
        val journalId = UUID.fromString("43000000-0000-4000-8000-000000000001")
        val interpretation = """{"summary":"Recorded facts: action field equals \"buy\".","observations":["User-provided reasoning: reasoning field equals \"Synthetic note\"."],"assumptions":["Possible assumptions: The Journal may omit context that could affect how its fields are understood."],"nextChecks":["Missing evidence/checks: No separately cited external source is attached to this Journal.","Neutral next question: Which Journal field would you like to clarify?"],"evidenceNote":"Evidence: Journal fields assetName, action, reasoning, emotion, occurredLocalAt, timeZone; Journal is the only source."}"""
        val tool = SyntheticFinanceJournalProductTool { ref -> registry.resolve(ref)?.let { b ->
            SyntheticJournalSnapshot(b.reference, b.requestId.toString(), "journal:${b.journalId}", b.revision, b.allowedFields)
        } }
        val handler = FinanceGeneralAnalysisSkillHandler(tool, ModelGateway { request ->
            ModelResult(request.executionReference, request.scope, "synthetic:model", "synthetic:model", interpretation, ModelUsage(4, 3, 7))
        }, ExecutionTelemetry { _, _, _ -> }, PortResultCorrelationValidator(), Clock.systemUTC())
        val actual = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        actual.createContext("/execute") { exchange ->
            if (exchange.requestHeaders.getFirst("Authorization") != "Bearer $secret") {
                denied.incrementAndGet(); exchange.sendResponseHeaders(401, -1); exchange.close()
            } else {
                accepted.incrementAndGet()
                val root = mapper.readTree(exchange.requestBody.readBytes())
                val c = root.get("context"); val scopeNode = c.get("scope")
                val refs = scopeNode.get("resourceReferences").iterator().asSequence().map { it.stringValue() }.toSet()
                val scope = ExecutionScope(scopeNode.get("productReference").stringValue(), scopeNode.get("tenantReference").stringValue(), refs)
                val execution = "synthetic-execution:${UUID.randomUUID()}"
                val ctx = ExecutionContext(scope, c.get("principalReference").stringValue(), c.get("requestReference").stringValue(), execution, c.get("correlationReference").stringValue())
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
                val body = mapper.writeValueAsBytes(out); exchange.responseHeaders.add("Content-Type", "application/json"); exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.use { it.write(body) }
            }
        }
        actual.start()
        val actualUri = URI("http://127.0.0.1:${actual.address.port}/execute")
        val proxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        proxy.createContext("/internal/shared-ai/v1/executions") { exchange ->
            val request = HttpRequest.newBuilder(actualUri).header("Authorization", "Bearer $secret").POST(HttpRequest.BodyPublishers.ofByteArray(exchange.requestBody.readBytes())).build()
            val result = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray())
            val response = if (tamperSource) {
                val altered = mapper.readTree(result.body()) as tools.jackson.databind.node.ObjectNode
                val fact = altered.get("evidence").get("items").get(0) as tools.jackson.databind.node.ObjectNode
                fact.putArray("sourceReferences").add("snapshot:${UUID.randomUUID()}")
                mapper.writeValueAsBytes(altered)
            } else result.body()
            exchange.responseHeaders.add("Content-Type", "application/json"); exchange.sendResponseHeaders(result.statusCode(), response.size.toLong()); exchange.responseBody.use { it.write(response) }
        }
        proxy.start()
        try {
            val unauth = HttpRequest.newBuilder(actualUri).POST(HttpRequest.BodyPublishers.noBody()).build()
            assertThat(HttpClient.newHttpClient().send(unauth, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401)
            val endpoint = URI("http://127.0.0.1:${proxy.address.port}")
            val delegate = FinanceSharedAiHttpClient(endpoint)
            val port = object : SyntheticJournalEvidencePort {
                override val journalEvidenceRegistry = registry
                override fun execute(request: FinanceSharedAiRequest): FinanceSharedAiOutcome = delegate.execute(request)
            }
            val contextFactory = FinanceExecutionContextFactory { o, refs, request -> FinanceSharedAiRequestContext("finance", "tenant:synthetic", refs, o.value, request, null, null) }
            val executionPort = FinanceGeneralAnalysisExecutionAdapter(contextFactory, port)
            val identity = object : CurrentUserPort { override fun currentUserId() = owner }
            val store = object : JournalReadStore {
                override fun findDetail(o: IdentityUserId, id: UUID): JournalDetailRecord? = if (o == owner && id == journalId) JournalDetailRecord(journalId, "investment", LocalDateTime.parse("2026-11-04T10:30:00"), "UTC", Instant.EPOCH, Instant.EPOCH, "A기업", "buy", "Synthetic note", "조급함", null, null, 4) else null
                override fun findStudyOpenQuestions(owner: IdentityUserId, journalId: UUID) = emptyList<String>()
                override fun findList(owner: IdentityUserId, cursor: JournalCursor?, limitPlusOne: Int, type: String?) = emptyList<JournalListRecord>()
            }
            val service = JournalReviewApplicationService(identity, JournalReadApplicationService(identity, store), FinanceGeneralAnalysisPolicyGuard(), executionPort, FinanceJournalReviewOutputValidator(FinanceGeneralAnalysisOutputValidator()), JournalReviewDataPermissionPort { _, _, _, _ -> true })
            val output = service.review(journalId)
            assertThat(output.summary).contains("A기업", "조급함")
            assertThat(output.evidenceNote).contains("revision 4")
            tamperSource = true
            org.assertj.core.api.Assertions.assertThatThrownBy { service.review(journalId) }.isInstanceOf(JournalReviewUnavailableException::class.java)
            assertThat(accepted.get()).isEqualTo(2); assertThat(denied.get()).isEqualTo(1)
        } finally { proxy.stop(0); actual.stop(0) }
    }
}
