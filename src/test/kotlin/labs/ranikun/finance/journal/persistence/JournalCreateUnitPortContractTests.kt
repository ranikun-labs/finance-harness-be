package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JOURNAL_CREATE_OPERATION
import labs.ranikun.finance.journal.application.JournalCreateCommand
import labs.ranikun.finance.journal.application.JournalCreateUnitPort
import labs.ranikun.finance.journal.application.JournalCreateUnitRequest
import labs.ranikun.finance.journal.application.JournalCreateUnitResult
import labs.ranikun.finance.journal.application.JournalDeletedException
import labs.ranikun.finance.journal.application.JournalIdempotencyConstraintViolationDetector
import labs.ranikun.finance.journal.application.ResolvedJournalTime
import labs.ranikun.finance.journal.domain.JournalAction
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.TransientDataAccessResourceException
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * [JournalCreateUnitPort] 공통 계약 시험(TCK). JPA 구현과 DynamoDB 구현이 같은 규칙을 통과해야 한다.
 * 구현별 차이(저장소 초기화, journalId 주입, 본문 존재·삭제 표시 확인)만 하위 클래스가 채운다.
 *
 * 패자 처리 규칙: 동시 패자는 예외(유일 위반으로 식별 가능, 또는 일시 실패)로 끝나거나, 쓰기 전 조회에서 승자를 본 경우 Replayed다.
 * 어느 경우든 같은 요청을 다시 보내면 승자의 journalId로 Replayed가 되어야 한다.
 */
abstract class JournalCreateUnitPortContractTests {

    protected abstract val port: JournalCreateUnitPort

    /** 구현별 멱등성 기록 조회(검증용). */
    protected abstract val idempotency: JournalIdempotencyRepository

    /** 구현별 저장소를 비우고 시험 준비를 한다. 매 시험 전에 호출된다. */
    protected abstract fun prepareStore()

    /** 다음 생성이 쓸 journalId를 정한다. 동시 시험에서는 호출마다 다른 값을 돌려주는 원천을 준다. */
    protected abstract fun setJournalIdSource(next: () -> UUID)

    /** 본문 항목이나 행이 저장소에 있는지 확인한다(구현별 원시 조회). */
    protected abstract fun journalBodyExists(journalId: UUID): Boolean

    /** 저널을 삭제 상태로 만든다(삭제 기능은 이 PR 범위 밖이므로 구현별 원시 쓰기로 만든다). */
    protected abstract fun markDeleted(journalId: UUID)

    private val owner = IdentityUserId("tck-user-a")
    private val fingerprint = "v1:sha256:${"a".repeat(64)}"
    private val otherFingerprint = "v1:sha256:${"b".repeat(64)}"
    private val firstId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000c1")
    private val secondId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000c2")

    @BeforeEach
    fun setUpStore() {
        prepareStore()
    }

    @Test
    fun newRequestWritesBodyAndRecordTogether() {
        setJournalIdSource { firstId }

        val result = port.create(request("tck-new", fingerprint))

        assertThat(result).isEqualTo(JournalCreateUnitResult.Created(firstId))
        assertThat(journalBodyExists(firstId)).isTrue()
        val record = idempotency.find(owner, JOURNAL_CREATE_OPERATION, "tck-new")
        assertThat(record).isNotNull
        assertThat(record!!.journalId).isEqualTo(firstId)
        assertThat(record.requestFingerprint).isEqualTo(fingerprint)
    }

    @Test
    fun sameFingerprintReplaysExistingJournalWithoutWritingAgain() {
        setJournalIdSource { firstId }
        port.create(request("tck-replay", fingerprint))
        setJournalIdSource { secondId }

        val result = port.create(request("tck-replay", fingerprint))

        assertThat(result).isEqualTo(JournalCreateUnitResult.Replayed(firstId))
        assertThat(journalBodyExists(secondId)).isFalse()
    }

    @Test
    fun differentFingerprintConflictsAndDoesNotExposeExistingId() {
        setJournalIdSource { firstId }
        port.create(request("tck-conflict", fingerprint))
        setJournalIdSource { secondId }

        val result = port.create(request("tck-conflict", otherFingerprint))

        assertThat(result).isEqualTo(JournalCreateUnitResult.Conflict)
        assertThat(journalBodyExists(secondId)).isFalse()
    }

    @Test
    fun replayOfDeletedJournalThrowsInsteadOfReplaying() {
        setJournalIdSource { firstId }
        port.create(request("tck-deleted", fingerprint))
        markDeleted(firstId)

        assertThatThrownBy { port.create(request("tck-deleted", fingerprint)) }
            .isInstanceOf(JournalDeletedException::class.java)
    }

    @Test
    fun midFailureLeavesNeitherBodyNorRecord() {
        // 같은 journalId가 이미 있으면 본문 쓰기가 실패한다. 그 뒤 멱등성 기록도 남아선 안 된다.
        setJournalIdSource { firstId }
        port.create(request("tck-existing", fingerprint))
        setJournalIdSource { firstId }

        assertThatThrownBy { port.create(request("tck-half", fingerprint)) }
            .isInstanceOf(RuntimeException::class.java)

        assertThat(idempotency.find(owner, JOURNAL_CREATE_OPERATION, "tck-half")).isNull()
        assertThat(idempotency.find(owner, JOURNAL_CREATE_OPERATION, "tck-existing")!!.journalId).isEqualTo(firstId)
    }

    @Test
    fun concurrentSameKeyHasExactlyOneCreatedAndLosersConvergeOnWinner() {
        setJournalIdSource { UUID.randomUUID() }
        val threads = 6
        val executor = Executors.newFixedThreadPool(threads)
        try {
            val outcomes = (1..threads).map {
                executor.submit(Callable<Any> {
                    try {
                        port.create(request("tck-race", fingerprint))
                    } catch (exception: Throwable) {
                        exception
                    }
                })
            }.map { it.get() }

            val created = outcomes.filterIsInstance<JournalCreateUnitResult.Created>()
            assertThat(created).hasSize(1)
            val winner = created.single().journalId
            val detector = JournalIdempotencyConstraintViolationDetector()
            outcomes.filter { it !is JournalCreateUnitResult.Created }.forEach { outcome ->
                when (outcome) {
                    is JournalCreateUnitResult.Replayed -> assertThat(outcome.journalId).isEqualTo(winner)
                    is DataIntegrityViolationException -> assertThat(detector.isNamespaceUniqueViolation(outcome)).isTrue()
                    is TransientDataAccessResourceException -> Unit
                    else -> throw AssertionError("unexpected loser outcome: ${outcome::class.java.name}")
                }
            }

            // 패자는 재시도하면 승자로 수렴해야 한다(일시 실패 포함).
            repeat(threads) {
                assertThat(port.create(request("tck-race", fingerprint))).isEqualTo(JournalCreateUnitResult.Replayed(winner))
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun request(key: String, fingerprint: String) = JournalCreateUnitRequest(
        owner = owner,
        idempotencyKey = key,
        requestFingerprint = fingerprint,
        command = JournalCreateCommand.Investment(
            assetName = "ETF",
            action = JournalAction.BUY,
            reasoning = "thesis",
            emotion = null,
            occurredAt = ResolvedJournalTime(
                occurredAt = Instant.parse("2026-08-12T05:30:00Z"),
                occurredLocalAt = LocalDateTime.of(2026, 8, 12, 14, 30),
                occurredTimeZone = "Asia/Seoul",
            ),
        ),
    )
}
