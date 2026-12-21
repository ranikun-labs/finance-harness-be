package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalIdempotencyConstraintViolationDetector
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import java.time.Instant
import java.util.UUID

/**
 * [JournalIdempotencyRepository] 포트 계약 테스트.
 * 구현체(현재 JPA 어댑터, 향후 DynamoDB 구현)가 같은 서브클래스 규칙을 통과해야 한다.
 * 이 저장소 애그리거트에는 금액(BigDecimal)·enum·정렬·페이지·nullable 필드가 없으므로 해당 계약은 두지 않는다.
 */
abstract class JournalIdempotencyRepositoryContractTests {

    protected abstract val repository: JournalIdempotencyRepository

    /** 외래키(journal_id → journals)를 만족하도록 구현체 저장소 상태와 무관한 방식으로 journal 행을 준비한다. */
    protected abstract fun seedJournal(journalId: UUID)

    private val operation = "journal.create.v1"
    private val owner = IdentityUserId("contract-user-a")
    private val fingerprint = "v1:sha256:${"a".repeat(64)}"
    private val createdAt = Instant.parse("2026-08-12T05:30:00Z")

    @Test
    fun findReturnsNullWhenNothingWasSaved() {
        assertThat(repository.find(owner, operation, "contract-missing")).isNull()
    }

    @Test
    fun saveThenFindReturnsSameFingerprintAndJournalId() {
        val journalId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000a1")
        seedJournal(journalId)

        repository.save(owner, operation, "contract-roundtrip", fingerprint, journalId, createdAt)

        val found = repository.find(owner, operation, "contract-roundtrip")
        assertThat(found).isNotNull
        assertThat(found!!.requestFingerprint).isEqualTo(fingerprint)
        assertThat(found.journalId).isEqualTo(journalId)
    }

    @Test
    fun lookupIsScopedByOwnerOperationAndKey() {
        val journalId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000a2")
        seedJournal(journalId)
        repository.save(owner, operation, "contract-scope", fingerprint, journalId, createdAt)

        assertThat(repository.find(IdentityUserId("contract-user-b"), operation, "contract-scope")).isNull()
        assertThat(repository.find(owner, "journal.other.v1", "contract-scope")).isNull()
        assertThat(repository.find(owner, operation, "contract-other-key")).isNull()
    }

    @Test
    fun duplicateNamespaceIsRejected() {
        val firstId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000a3")
        val secondId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000a4")
        seedJournal(firstId)
        seedJournal(secondId)
        repository.save(owner, operation, "contract-dup", fingerprint, firstId, createdAt)

        // 실제 복구 경로(JournalCreateApplicationService)와 같은 의미로 확인한다:
        // 예외는 DataIntegrityViolationException이고, namespace 유일 제약 위반으로 식별되어야 한다.
        assertThatThrownBy {
            repository.save(owner, operation, "contract-dup", fingerprint, secondId, createdAt)
        }.isInstanceOfSatisfying(DataIntegrityViolationException::class.java) { exception ->
            assertThat(JournalIdempotencyConstraintViolationDetector().isNamespaceUniqueViolation(exception)).isTrue()
        }

        assertThat(repository.find(owner, operation, "contract-dup")!!.journalId).isEqualTo(firstId)
    }
}
