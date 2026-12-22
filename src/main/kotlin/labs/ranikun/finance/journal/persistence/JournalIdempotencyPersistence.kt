package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.domain.JournalIdempotencyRecord
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Repository
import java.time.Instant
import java.util.UUID

/** 저장소 선택 프로퍼티: `finance.journal.idempotency.store=jpa|dynamodb` (기본 jpa). */
const val JOURNAL_IDEMPOTENCY_STORE_PREFIX = "finance.journal.idempotency"
const val JOURNAL_IDEMPOTENCY_STORE_NAME = "store"

/**
 * JPA(Spring Data) 리포지토리를 감싸 [JournalIdempotencyRepository] 포트를 구현하는 어댑터.
 * 기본 저장소다. `finance.journal.idempotency.store`가 `jpa`(미설정 포함)일 때만 등록된다.
 */
@Repository
@ConditionalOnProperty(prefix = JOURNAL_IDEMPOTENCY_STORE_PREFIX, name = [JOURNAL_IDEMPOTENCY_STORE_NAME], havingValue = "jpa", matchIfMissing = true)
class JpaJournalIdempotencyRepositoryAdapter(
    private val repository: JournalIdempotencyRecordJpaRepository,
) : JournalIdempotencyRepository {

    override fun find(
        owner: IdentityUserId,
        operation: String,
        idempotencyKey: String,
    ): JournalIdempotencyRecord? = repository
        .findByIdentityUserIdAndOperationAndIdempotencyKey(owner.value, operation, idempotencyKey)
        ?.let { record ->
            JournalIdempotencyRecord(
                requestFingerprint = record.requestFingerprint,
                journalId = record.journalId,
            )
        }

    override fun save(
        owner: IdentityUserId,
        operation: String,
        idempotencyKey: String,
        requestFingerprint: String,
        journalId: UUID,
        createdAt: Instant,
    ) {
        repository.saveAndFlush(
            JournalIdempotencyRecordEntity(
                identityUserId = owner.value,
                operation = operation,
                idempotencyKey = idempotencyKey,
                requestFingerprint = requestFingerprint,
                journalId = journalId,
                createdAt = createdAt,
            ),
        )
    }
}
