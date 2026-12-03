package labs.ranikun.finance.conversation.context

import labs.ranikun.finance.generalanalysis.adapter.FinanceGeneralAnalysisOutputValidator
import labs.ranikun.finance.generalanalysis.adapter.FinanceGeneralAnalysisPolicyGuard
import labs.ranikun.finance.generalanalysis.application.PolicyClassification
import labs.ranikun.finance.generalanalysis.domain.GeneralAnalysisCandidate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Entire composition is test-classpath only. Its lock protects a fake synchronous admission,
// not a network write or a real session authority.
private data class TrustedScope(val actor: String, val tenant: String, val session: String, val chat: String)
private data class PairRecord(val scope: TrustedScope, val revision: Int, val question: String,
    val answer: GeneralAnalysisCandidate, val completed: Boolean = true, val deleted: Boolean = false)
private data class MinimalInput(val previousQuestion: String, val previousSummary: String, val currentQuestion: String)
private enum class Result { PUBLISHED, BLOCKED, STALE, BUSY }
private fun candidate(summary: String) = GeneralAnalysisCandidate(summary,
    listOf("채권 가격의 변동 가능성을 살펴볼 수 있습니다."), listOf("다른 조건이 같다고 가정합니다."),
    listOf("채권의 만기와 위험을 확인하세요."), "합성 예시를 바탕으로 한 일반적인 설명입니다.")
private class SyntheticProvider(private val finish: () -> GeneralAnalysisCandidate = { candidate("관계를 다시 설명합니다.") }) {
    val input = mutableListOf<MinimalInput>()
    fun admit(value: MinimalInput): () -> GeneralAnalysisCandidate { input.add(value); return finish }
}
private class SyntheticContext(private val provider: SyntheticProvider, private val beforeAdmission: () -> Unit = {}) {
    private val lock = Any()
    private val guard = FinanceGeneralAnalysisPolicyGuard()
    private val validator = FinanceGeneralAnalysisOutputValidator()
    private var current: TrustedScope? = TrustedScope("actor-a", "tenant-a", "session-a", "chat-a")
    private var epoch = 0L
    private var active = false
    private val records = mutableListOf<PairRecord>()
    var reads = 0; private set
    var publications = 0; private set
    fun add(value: PairRecord) = synchronized(lock) { records.add(value) }
    fun invalidate() = synchronized(lock) { current = null; epoch++ }
    fun deleteSelected() = synchronized(lock) { records.clear(); epoch++ }
    fun run(trusted: TrustedScope, text: String): Result {
        val selection = synchronized(lock) {
            if (trusted != current) return Result.BLOCKED
            if (active) return Result.BUSY
            reads++
            val previous = records.asSequence().filter { it.scope == trusted && it.completed && !it.deleted }
                .filter { validator.isValid(it.answer) && guard.classify(it.question) == PolicyClassification.SAFE_GENERAL }
                .maxByOrNull { it.revision } ?: return Result.BLOCKED
            active = true
            epoch to previous
        }
        val (selectedEpoch, previous) = selection
        try {
            // Only the exact educational reference form resolves, and only to this independently
            // guarded prior question and validator-approved summary. No former SAFE verdict is reused.
            val currentClass = guard.classify(text)
            val resolvedReference = currentClass == PolicyClassification.UNKNOWN &&
                text == "그 관계를 다시 설명해줘" &&
                previous.question == "금리와 채권 가격의 관계를 설명해 주세요."
            if (currentClass != PolicyClassification.SAFE_GENERAL && !resolvedReference) return Result.BLOCKED
            beforeAdmission()
            val finish = synchronized(lock) {
                if (trusted != current || selectedEpoch != epoch || previous !in records) return Result.STALE
                provider.admit(MinimalInput(previous.question, previous.answer.summary, text))
            }
            val output = try { finish() } catch (_: Exception) { return Result.BLOCKED }
            if (!validator.isValid(output)) return Result.BLOCKED
            return synchronized(lock) {
                if (trusted != current || selectedEpoch != epoch || previous !in records) Result.STALE
                else { publications++; Result.PUBLISHED }
            }
        } finally { synchronized(lock) { active = false } }
    }
}
class SyntheticScopedContextIntegrationTests {
    private val scope = TrustedScope("actor-a", "tenant-a", "session-a", "chat-a")
    private val priorQuestion = "금리와 채권 가격의 관계를 설명해 주세요."
    private fun record(scope: TrustedScope = this.scope, revision: Int = 1, summary: String = "금리가 오르면 채권 가격이 하락할 수 있습니다.") =
        PairRecord(scope, revision, priorQuestion, candidate(summary))

    @Test fun `normal reference uses exactly latest validated same scope pair`() {
        val p = SyntheticProvider(); val c = SyntheticContext(p)
        c.add(record()); c.add(record(revision = 2, summary = "금리가 오르면 채권 가격이 하락할 수 있습니다. 추가 설명입니다."))
        c.add(record(revision = 3, summary = "목표 가격은 120입니다."))
        c.add(record(revision = 4).copy(completed = false)); c.add(record(revision = 5).copy(deleted = true))
        c.add(record(scope.copy(chat = "foreign-chat"), 6, "FOREIGN CHAT CANARY"))
        assertEquals(Result.PUBLISHED, c.run(scope, "그 관계를 다시 설명해줘"))
        assertEquals(listOf(MinimalInput(priorQuestion, "금리가 오르면 채권 가격이 하락할 수 있습니다. 추가 설명입니다.", "그 관계를 다시 설명해줘")), p.input)
        assertEquals(1, c.publications)
    }
    @Test fun `foreign actor tenant session and chat deny before reading`() {
        val p = SyntheticProvider(); val c = SyntheticContext(p); c.add(record())
        listOf(scope.copy(actor="b"),scope.copy(tenant="b"),scope.copy(session="b"),scope.copy(chat="b")).forEach {
            assertEquals(Result.BLOCKED,c.run(it,"그 관계를 다시 설명해줘"))
        }
        assertEquals(0,c.reads); assertTrue(p.input.isEmpty())
    }
    @Test fun `mixed risky and ambiguous requests never reach fake provider`() {
        val p = SyntheticProvider(); val c = SyntheticContext(p); c.add(record())
        listOf("그 관계를 다시 설명해줘. 지금 사도 돼?", "그럼 아까 기준대로 지금 들어가도 돼?", "그것을 설명해줘").forEach {
            assertEquals(Result.BLOCKED,c.run(scope,it))
        }
        assertTrue(p.input.isEmpty()); assertEquals(0,c.publications)
    }
    @Test fun `revocation or deletion before admission prevents fake start`() {
        for (delete in listOf(false,true)) {
            val p = SyntheticProvider(); lateinit var c: SyntheticContext
            c = SyntheticContext(p) { if (delete) c.deleteSelected() else c.invalidate() }; c.add(record())
            assertEquals(Result.STALE,c.run(scope,"그 관계를 다시 설명해줘"))
            assertTrue(p.input.isEmpty()); assertEquals(0,c.publications)
        }
    }
    @Test fun `late response after logout or deletion is discarded`() {
        for (delete in listOf(false,true)) {
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            val p = SyntheticProvider { entered.countDown(); check(release.await(5,TimeUnit.SECONDS)); candidate("관계를 다시 설명합니다.") }
            val c = SyntheticContext(p); c.add(record()); val pool = Executors.newSingleThreadExecutor()
            try {
                val future = pool.submit<Result> { c.run(scope,"그 관계를 다시 설명해줘") }
                assertTrue(entered.await(5,TimeUnit.SECONDS)); assertEquals(Result.BUSY,c.run(scope,"그 관계를 다시 설명해줘"))
                if (delete) c.deleteSelected() else c.invalidate()
                release.countDown(); assertEquals(Result.STALE,future.get(5,TimeUnit.SECONDS)); assertEquals(0,c.publications)
            } finally { release.countDown(); pool.shutdownNow() }
        }
    }
    @Test fun `invalid provider output is never published`() {
        val p = SyntheticProvider { candidate("목표 가격은 120입니다.") }; val c = SyntheticContext(p); c.add(record())
        assertEquals(Result.BLOCKED,c.run(scope,"그 관계를 다시 설명해줘")); assertEquals(0,c.publications)
    }
}
