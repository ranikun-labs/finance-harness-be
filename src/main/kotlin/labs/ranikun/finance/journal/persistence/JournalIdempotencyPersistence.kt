package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.domain.JournalIdempotencyRecord
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.springframework.stereotype.Repository
import java.time.Instant
import java.util.UUID

/** JPA(Spring Data) 리포지토리를 감싸 [JournalIdempotencyRepository] 포트를 구현하는 어댑터. */
@Repository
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
