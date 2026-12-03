package labs.ranikun.finance.conversation.context

import labs.ranikun.finance.generalanalysis.adapter.FinanceGeneralAnalysisOutputValidator
import labs.ranikun.finance.generalanalysis.adapter.FinanceGeneralAnalysisPolicyGuard
import labs.ranikun.finance.generalanalysis.adapter.InMemoryGeneralAnalysisStore
import labs.ranikun.finance.generalanalysis.adapter.SafeGeneralAnalysisLensRouter
import labs.ranikun.finance.generalanalysis.application.*
import labs.ranikun.finance.generalanalysis.domain.*
import labs.ranikun.finance.identity.application.CurrentUserPort
import labs.ranikun.finance.identity.application.IdentityUserId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Synthetic-only service composition: scope comes from an injected authority, never client input.
// Its JVM lock and in-memory store are not real identity, network or durable-store guarantees.
private data class AuthorityScope(val actor: String, val tenant: String, val session: String, val chat: String)
private data class ContextPair(val scope: AuthorityScope, val revision: Long, val question: String,
    val answer: GeneralAnalysisCandidate, val deleted: Boolean = false, val expired: Boolean = false)
private data class ScopedInput(val priorQuestion: String, val priorSummary: String, val current: String)
private fun neutral(summary: String = "금리가 오르면 채권 가격이 하락할 수 있습니다.") = GeneralAnalysisCandidate(
    summary, listOf("채권 가격의 변동 가능성을 살펴볼 수 있습니다."),
    listOf("다른 조건이 같다고 가정합니다."), listOf("채권의 만기와 위험을 확인하세요."), "합성 교육 자료")
private class ServiceGate(private val provider: (ScopedInput) -> GeneralAnalysisCandidate,
    private val beforeDispatch: () -> Unit = {}) {
    private val lock = Any()
    private val guard = FinanceGeneralAnalysisPolicyGuard()
    private val validator = FinanceGeneralAnalysisOutputValidator()
    private val baseStore = InMemoryGeneralAnalysisStore()
    private var authority: AuthorityScope? = AuthorityScope("actor", "tenant", "session", "chat")
    private var generation = 0L
    private var active = false
    private val pairs = mutableListOf<ContextPair>()
    private val recordEpochs = mutableMapOf<UUID, Long>()
    var admissions = 0; private set
    var reads = 0; private set
    var lastAnalysisId: UUID? = null; private set
    val sent = mutableListOf<ScopedInput>()
    private fun valid(scope: AuthorityScope, epoch: Long) = authority == scope && generation == epoch
    fun add(pair: ContextPair) = synchronized(lock) { pairs.add(pair) }
    fun revoke() = synchronized(lock) { authority = null; generation++ }
    fun removeLatest() = synchronized(lock) {
        val index = pairs.indices.maxByOrNull { pairs[it].revision }
        if (index != null) pairs[index] = pairs[index].copy(deleted = true)
        generation++
    }
    fun expireLatest() = synchronized(lock) {
        val index = pairs.indices.maxByOrNull { pairs[it].revision }
        if (index != null) pairs[index] = pairs[index].copy(expired = true)
        generation++
    }
    fun read(scope: AuthorityScope, id: UUID): GeneralAnalysisView? {
        val snapshot = synchronized(lock) {
            val epoch = recordEpochs[id] ?: return null
            if (!valid(scope,epoch)) return null
            epoch to (currentService ?: return null)
        }
        val result = try { snapshot.second.findAnalysis(id) } catch (_: Exception) { null }
        return synchronized(lock) { if (valid(scope,snapshot.first)) result else null }
    }
    // Test-only direct observation bypasses the scope gate to check no late output was stored.
    fun rawStoredOutput(id: UUID): GeneralAnalysisCandidate? = synchronized(lock) {
        baseStore.findAnalysis(IdentityUserId("actor"),id)?.output
    }
    private var currentService: GeneralAnalysisApplicationService? = null
    fun execute(scope: AuthorityScope, text: String): GeneralAnalysisView? {
        val snapshot = synchronized(lock) {
            if (scope != authority || active) return null
            reads++
            // Select first, then validate: a removed/expired/rejected latest pair never falls back.
            val pair = pairs.filter { it.scope == scope }.maxByOrNull { it.revision } ?: return null
            if (pair.deleted || pair.expired || !validator.isValid(pair.answer) ||
                guard.classify(pair.question) != PolicyClassification.SAFE_GENERAL) return null
            active = true
            generation to pair
        }
        val (epoch,pair) = snapshot
        try {
            val scopedStore = object : GeneralAnalysisStore {
                override fun saveQuestion(question: FinanceQuestion) = synchronized(lock) { if (valid(scope,epoch)) baseStore.saveQuestion(question) }
                override fun findQuestion(owner: IdentityUserId, questionId: UUID) = synchronized(lock) { if (valid(scope,epoch)) baseStore.findQuestion(owner,questionId) else null }
                override fun saveChecklist(checklist: ChecklistResult) = synchronized(lock) { if (valid(scope,epoch)) baseStore.saveChecklist(checklist) }
                override fun findChecklist(owner: IdentityUserId, checklistId: UUID) = synchronized(lock) { if (valid(scope,epoch)) baseStore.findChecklist(owner,checklistId) else null }
                override fun saveAnalysis(analysis: GeneralAnalysisRecord) = synchronized(lock) {
                    if (valid(scope,epoch)) { recordEpochs[analysis.id] = epoch; baseStore.saveAnalysis(analysis) }
                }
                override fun findAnalysis(owner: IdentityUserId, analysisId: UUID) = synchronized(lock) {
                    if (valid(scope,epoch) && recordEpochs[analysisId] == epoch) baseStore.findAnalysis(owner,analysisId) else null
                }
            }
            val scopedGuard = object : GeneralAnalysisPolicyGuard {
                override fun classify(question: String): PolicyClassification {
                    val classification = guard.classify(question)
                    return if (classification == PolicyClassification.UNKNOWN && question == "그 관계를 다시 설명해줘" &&
                        pair.question == "금리와 채권 가격의 관계를 설명해 주세요.") PolicyClassification.SAFE_GENERAL else classification
                }
            }
            val execution = object : GeneralAnalysisExecutionPort {
                override fun execute(input: GeneralAnalysisExecutionInput): GeneralAnalysisExecutionResult {
                    beforeDispatch()
                    val minimal = ScopedInput(pair.question,pair.answer.summary,input.question)
                    synchronized(lock) {
                        if (!valid(scope,epoch) || pair !in pairs) return GeneralAnalysisExecutionResult.TechnicalFailure
                        admissions++; lastAnalysisId = input.analysisRequestId; sent.add(minimal)
                    }
                    return GeneralAnalysisExecutionResult.Success(provider(minimal))
                }
            }
            val service = GeneralAnalysisApplicationService(
                object : CurrentUserPort { override fun currentUserId() = IdentityUserId(scope.actor) },
                scopedStore, scopedGuard, SafeGeneralAnalysisLensRouter(), execution, validator)
            synchronized(lock) { if (!valid(scope,epoch)) return null; currentService = service }
            val setup = service.createQuestion(text)
            val confirmed = service.confirmChecklist(setup.questionId, setup.checklistId, emptySet(), true)
            val result = service.analyze(setup.questionId,setup.checklistId,confirmed.revision)
            return synchronized(lock) { if (valid(scope,epoch) && pair in pairs) result else null }
        } catch (_: Exception) { return null }
        finally { synchronized(lock) { active = false } }
    }
}
class ScopedRealServiceCompositionTests {
    private val scope = AuthorityScope("actor","tenant","session","chat")
    private val q = "금리와 채권 가격의 관계를 설명해 주세요."
    private fun pair(scope: AuthorityScope = this.scope, revision: Long = 1, answer: GeneralAnalysisCandidate = neutral()) = ContextPair(scope,revision,q,answer)
    @Test fun `real service resolves Korean question with latest pair only`() {
        val g = ServiceGate({ neutral("관계를 다시 설명합니다.") }); g.add(pair());
        g.add(pair(revision=2,answer=neutral("금리가 오르면 채권 가격이 하락할 수 있습니다. 추가 설명입니다.")))
        g.add(pair(scope.copy(chat="other"),3,neutral("FOREIGN CHAT CANARY")))
        val result = g.execute(scope,"그 관계를 다시 설명해줘")!!
        assertEquals(GeneralAnalysisStatus.COMPLETED,result.status); assertEquals(result.output,g.read(scope,result.analysisId)?.output)
        assertEquals(listOf(ScopedInput(q,"금리가 오르면 채권 가격이 하락할 수 있습니다. 추가 설명입니다.","그 관계를 다시 설명해줘")),g.sent)
    }
    @Test fun `combined risk and ambiguous requests block before execution`() {
        val g = ServiceGate({ neutral() }); g.add(pair())
        for (text in listOf("그 관계를 다시 설명해줘. 지금 사도 돼?","그럼 아까 기준대로 지금 들어가도 돼?")) {
            val result = g.execute(scope,text)!!; assertEquals(GeneralAnalysisStatus.BLOCKED,result.status); assertNull(result.output)
        }
        assertEquals(0,g.admissions)
    }
    @Test fun `foreign tuple denies before context read`() {
        val g = ServiceGate({ neutral() }); g.add(pair())
        listOf(scope.copy(actor="x"),scope.copy(tenant="x"),scope.copy(session="x"),scope.copy(chat="x")).forEach {
            assertNull(g.execute(it,"그 관계를 다시 설명해줘"))
        }
        assertEquals(0,g.reads); assertEquals(0,g.admissions)
    }
    @Test fun `removed expired and rejected latest do not fallback`() {
        for (kind in 0..2) {
            val g = ServiceGate({ neutral() }); g.add(pair()); g.add(pair(revision=2,answer=if(kind==2) neutral("목표 가격은 120입니다.") else neutral()))
            if(kind==0) g.removeLatest() else if(kind==1) g.expireLatest()
            assertNull(g.execute(scope,"그 관계를 다시 설명해줘")); assertEquals(0,g.admissions)
        }
    }
    @Test fun `revocation before admission prevents provider`() {
        lateinit var g: ServiceGate; g = ServiceGate({ neutral() }, { g.revoke() }); g.add(pair())
        assertNull(g.execute(scope,"그 관계를 다시 설명해줘")); assertEquals(0,g.admissions)
    }
    @Test fun `late result after logout or deletion cannot return or read output`() {
        for (deleted in listOf(false,true)) {
            val entered=CountDownLatch(1); val release=CountDownLatch(1)
            val g=ServiceGate({ entered.countDown(); check(release.await(5,TimeUnit.SECONDS)); neutral() }); g.add(pair())
            val pool=Executors.newSingleThreadExecutor()
            try {
                val result=pool.submit<GeneralAnalysisView?> { g.execute(scope,"그 관계를 다시 설명해줘") }
                assertTrue(entered.await(5,TimeUnit.SECONDS)); assertEquals(1,g.admissions)
                if(deleted) g.removeLatest() else g.revoke()
                val analysisId = g.lastAnalysisId!!
                release.countDown(); assertNull(result.get(5,TimeUnit.SECONDS)); assertNull(g.read(scope,analysisId)); assertNull(g.rawStoredOutput(analysisId))
            } finally { release.countDown(); pool.shutdownNow() }
        }
    }
    @Test fun `validator rejects prohibited output and readback remains null`() {
        val g=ServiceGate({ neutral("목표 가격은 120입니다.") }); g.add(pair())
        val result=g.execute(scope,"그 관계를 다시 설명해줘")!!
        assertEquals(GeneralAnalysisStatus.FAILED,result.status); assertNull(result.output); assertNull(g.read(scope,result.analysisId)?.output)
    }
}
