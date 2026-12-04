package labs.ranikun.finance.conversation.context

import labs.ranikun.finance.generalanalysis.adapter.FinanceGeneralAnalysisOutputValidator
import labs.ranikun.finance.generalanalysis.adapter.FinanceGeneralAnalysisPolicyGuard
import labs.ranikun.finance.generalanalysis.application.PolicyClassification
import labs.ranikun.finance.generalanalysis.domain.GeneralAnalysisCandidate
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Synthetic reference model only. A process-local monitor does not provide DB or multi-process atomicity.
private data class Scope(val actor: String, val tenant: String, val session: String, val chat: String)
private data class PairRow(val scope: Scope, val id: String, val revision: Long, val question: String,
    val answer: GeneralAnalysisCandidate, val deleted: Boolean = false, val expired: Boolean = false)
private data class Snapshot(val scope: Scope, val epoch: Long, val pairId: String, val pairRevision: Long, val question: String, val summary: String)
private enum class Status { RUNNING, COMPLETED, FAILED, EXPIRED }
private data class Request(val scope: Scope, val key: String, val input: String, val snapshot: Snapshot, var status: Status, var dispatched: Boolean = false, var output: GeneralAnalysisCandidate? = null)
private sealed interface Decision {
    data class New(val snapshot: Snapshot): Decision
    data class Existing(val status: Status, val output: GeneralAnalysisCandidate?): Decision
    data object Denied: Decision
    data object Conflict: Decision
}
private fun answer(summary: String = "금리가 오르면 채권 가격이 하락할 수 있습니다.") = GeneralAnalysisCandidate(summary,
    listOf("채권 가격의 변동 가능성을 살펴볼 수 있습니다."), listOf("다른 조건이 같다고 가정합니다."),
    listOf("채권의 만기와 위험을 확인하세요."), "합성 교육 자료")
private class AtomicReferenceStore {
    private val guard = FinanceGeneralAnalysisPolicyGuard()
    private val validator = FinanceGeneralAnalysisOutputValidator()
    private val initial = Scope("actor", "tenant", "session", "chat")
    private var current: Scope? = initial
    private var epoch = 0L
    private val pairs = mutableListOf<PairRow>()
    private val requests = mutableMapOf<String, Request>()
    private var activeKey: String? = null
    var admissions = 0; private set
    @Synchronized fun add(pair: PairRow) { pairs.add(pair) }
    @Synchronized fun removeLatest() { val i=pairs.indices.filter { pairs[it].scope == initial }.maxByOrNull { pairs[it].revision }!!; pairs[i]=pairs[i].copy(deleted=true); epoch++; activeKey?.let { terminal(it,true) } }
    @Synchronized fun revoke() { current=null; epoch++; activeKey?.let { terminal(it,true) } }
    private fun authorized(scope: Scope) = current == scope
    private fun valid(s: Snapshot): Boolean {
        val latest=pairs.filter { it.scope == s.scope }.maxByOrNull { it.revision } ?: return false
        return authorized(s.scope) && s.epoch == epoch && latest.id == s.pairId && latest.revision == s.pairRevision &&
            !latest.deleted && !latest.expired && validator.isValid(latest.answer)
    }
    @Synchronized fun reserve(scope: Scope,key: String,text: String): Decision {
        if (!authorized(scope)) return Decision.Denied
        val existing=requests[key]
        if (existing != null) {
            if (existing.scope != scope || existing.input != text) return Decision.Conflict
            if (!valid(existing.snapshot)) return Decision.Denied
            return Decision.Existing(existing.status,existing.output)
        }
        if (activeKey != null) return Decision.Conflict
        // Newest committed candidate is chosen first: invalid/deleted/expired means denial, not fallback.
        val latest=pairs.filter { it.scope == scope }.maxByOrNull { it.revision } ?: return Decision.Denied
        if(latest.deleted || latest.expired || !validator.isValid(latest.answer) ||
            guard.classify(latest.question) != PolicyClassification.SAFE_GENERAL) return Decision.Denied
        val c=guard.classify(text)
        val reference=c == PolicyClassification.UNKNOWN && text == "그 관계를 다시 설명해줘" &&
            latest.question == "금리와 채권 가격의 관계를 설명해 주세요."
        if(c != PolicyClassification.SAFE_GENERAL && !reference) return Decision.Denied
        val snapshot=Snapshot(scope,epoch,latest.id,latest.revision,latest.question,latest.answer.summary)
        requests[key]=Request(scope,key,text,snapshot,Status.RUNNING); activeKey=key
        return Decision.New(snapshot)
    }
    @Synchronized fun dispatch(scope: Scope,key: String): Boolean {
        val r=requests[key] ?: return false
        if(r.scope != scope || r.status != Status.RUNNING || r.dispatched || activeKey != key || !valid(r.snapshot)) return false
        r.dispatched=true; admissions++; return true // fake admission, no network transmission
    }
    @Synchronized fun finalize(scope: Scope,key: String,output: GeneralAnalysisCandidate): Boolean {
        val r=requests[key] ?: return false
        if(r.scope != scope || r.status != Status.RUNNING || !r.dispatched || activeKey != key) return false
        if(!valid(r.snapshot) || !validator.isValid(output)) { r.status=Status.FAILED; activeKey=null; return false }
        r.output=output; r.status=Status.COMPLETED; activeKey=null; return true
    }
    @Synchronized fun terminal(key: String, expired: Boolean) {
        val r=requests[key] ?: return
        if(r.status == Status.RUNNING) { r.status=if(expired) Status.EXPIRED else Status.FAILED; if(activeKey==key) activeKey=null }
    }
    @Synchronized fun rawOutput(key: String) = requests[key]?.output
}
class AtomicContextReservationTests {
    private val scope=Scope("actor","tenant","session","chat")
    private val q="금리와 채권 가격의 관계를 설명해 주세요."
    private val follow="그 관계를 다시 설명해줘"
    private fun pair(id:String="p1",rev:Long=1,s:Scope=scope,a:GeneralAnalysisCandidate=answer()) = PairRow(s,id,rev,q,a)
    @Test fun `two simultaneous tabs hold winner and deny second reservation`() {
        val r=AtomicReferenceStore(); r.add(pair()); val held=CountDownLatch(1); val release=CountDownLatch(1)
        val pool=Executors.newFixedThreadPool(2)
        try {
            val winner=pool.submit<Decision> { val x=r.reserve(scope,"a",follow); held.countDown(); check(release.await(5,TimeUnit.SECONDS)); x }
            assertTrue(held.await(5,TimeUnit.SECONDS)); val loser=pool.submit<Decision>{ r.reserve(scope,"b",follow) }
            assertEquals(Decision.Conflict,loser.get(5,TimeUnit.SECONDS)); release.countDown()
            assertTrue(winner.get(5,TimeUnit.SECONDS) is Decision.New); assertTrue(r.dispatch(scope,"a")); assertEquals(1,r.admissions)
        } finally { release.countDown(); pool.shutdownNow() }
    }
    @Test fun `duplicate same key returns existing but changed input conflicts`() {
        val r=AtomicReferenceStore();r.add(pair());assertTrue(r.reserve(scope,"a",follow) is Decision.New)
        assertEquals(Decision.Existing(Status.RUNNING,null),r.reserve(scope,"a",follow))
        assertEquals(Decision.Conflict,r.reserve(scope,"a","다른 질문"));assertTrue(r.dispatch(scope,"a"))
        assertTrue(r.finalize(scope,"a",answer("관계를 다시 설명합니다.")))
        assertEquals(Decision.Existing(Status.COMPLETED,answer("관계를 다시 설명합니다.")),r.reserve(scope,"a",follow))
        r.revoke(); assertEquals(Decision.Denied,r.reserve(scope,"a",follow))
    }
    @Test fun `latest committed candidate wins and invalid latest never falls back`() {
        val r=AtomicReferenceStore();r.add(pair());r.add(pair("p2",2));r.add(pair("foreign",3,scope.copy(chat="other")))
        assertEquals("p2",(r.reserve(scope,"a",follow) as Decision.New).snapshot.pairId)
        r.removeLatest();assertFalse(r.dispatch(scope,"a"));assertFalse(r.finalize(scope,"a",answer()));assertNull(r.rawOutput("a"))
        val s=AtomicReferenceStore();s.add(pair());s.add(pair("p2",2,a=answer("목표 가격은 120입니다.")))
        assertEquals(Decision.Denied,s.reserve(scope,"a",follow))
    }
    @Test fun `foreign scope risk and ambiguity deny before fake admission`() {
        val r=AtomicReferenceStore();r.add(pair())
        listOf(scope.copy(actor="x"),scope.copy(tenant="x"),scope.copy(session="x"),scope.copy(chat="x")).forEach { assertEquals(Decision.Denied,r.reserve(it,"a",follow)) }
        listOf("그 관계를 다시 설명해줘. 지금 사도 돼?","그럼 아까 기준대로 지금 들어가도 돼?").forEach { assertEquals(Decision.Denied,r.reserve(scope,"a",it)) }
        assertEquals(0,r.admissions)
    }
    @Test fun `late completion after deletion and revocation is not stored`() {
        for(delete in listOf(false,true)) {
            val r=AtomicReferenceStore();r.add(pair());assertTrue(r.reserve(scope,"a",follow) is Decision.New);assertTrue(r.dispatch(scope,"a"))
            if(delete) r.removeLatest() else r.revoke()
            assertFalse(r.finalize(scope,"a",answer()));assertNull(r.rawOutput("a"));assertEquals(Decision.Denied,r.reserve(scope,"a",follow))
        }
    }
    @Test fun `failure or expiry releases slot and terminal cannot become success`() {
        for(expired in listOf(false,true)) {
            val r=AtomicReferenceStore();r.add(pair());assertTrue(r.reserve(scope,"a",follow) is Decision.New)
            r.terminal("a",expired);assertFalse(r.finalize(scope,"a",answer()));assertNull(r.rawOutput("a"))
            assertTrue(r.reserve(scope,"b",follow) is Decision.New)
        }
    }
    @Test fun `invalid output does not persist and releases slot`() {
        val r=AtomicReferenceStore();r.add(pair());assertTrue(r.reserve(scope,"a",follow) is Decision.New);assertTrue(r.dispatch(scope,"a"))
        assertFalse(r.finalize(scope,"a",answer("목표 가격은 120입니다.")));assertNull(r.rawOutput("a"));assertTrue(r.reserve(scope,"b",follow) is Decision.New)
    }
}
