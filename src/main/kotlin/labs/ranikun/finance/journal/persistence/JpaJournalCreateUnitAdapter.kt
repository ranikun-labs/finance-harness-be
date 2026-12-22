package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JOURNAL_CREATE_OPERATION
import labs.ranikun.finance.journal.application.JournalCreateUnitPort
import labs.ranikun.finance.journal.application.JournalCreateUnitRequest
import labs.ranikun.finance.journal.application.JournalCreateUnitResult
import labs.ranikun.finance.journal.application.JournalDeletedException
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.application.JournalNotFoundException
import labs.ranikun.finance.journal.application.JournalStore
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * [JournalCreateUnitPort]의 JPA 구현(기준 구현). 본문 저장과 멱등성 기록을 한 트랜잭션에서 쓴다.
 * 유일 제약 위반은 예외로 전파되어 트랜잭션이 롤백되고, 호출자가 승자를 재조회한다(기존 동작 그대로).
 * `finance.journal.idempotency.store`가 jpa(미설정 포함)일 때만 등록된다.
 */
@Component
@ConditionalOnProperty(prefix = JOURNAL_IDEMPOTENCY_STORE_PREFIX, name = [JOURNAL_IDEMPOTENCY_STORE_NAME], havingValue = "jpa", matchIfMissing = true)
class JpaJournalCreateUnitAdapter(
    private val journalIdGenerator: JournalIdGenerator,
    private val journalStore: JournalStore,
    private val idempotencyStore: JournalIdempotencyRepository,
    private val clock: Clock,
    private val jdbc: JdbcTemplate,
) : JournalCreateUnitPort {

    @Transactional
    override fun create(request: JournalCreateUnitRequest): JournalCreateUnitResult {
        val owner = request.owner
        val existing = idempotencyStore.find(owner, JOURNAL_CREATE_OPERATION, request.idempotencyKey)
        if (existing != null) {
            if (existing.requestFingerprint != request.requestFingerprint) {
                return JournalCreateUnitResult.Conflict
            }
            requireActiveForReplay(owner, existing.journalId)
            return JournalCreateUnitResult.Replayed(existing.journalId)
        }

        val journalId = journalIdGenerator.generate()
        journalStore.save(journalId, owner, request.command)
        idempotencyStore.save(
            owner = owner,
            operation = JOURNAL_CREATE_OPERATION,
            idempotencyKey = request.idempotencyKey,
            requestFingerprint = request.requestFingerprint,
            journalId = journalId,
            createdAt = Instant.now(clock),
        )
        return JournalCreateUnitResult.Created(journalId)
    }

    /** 저널 루트 행을 잠그고 확인한다. 잠금은 호출자 트랜잭션이 끝날 때까지 유지된다. */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun requireActiveForReplay(owner: IdentityUserId, journalId: UUID) {
        val row = jdbc.queryForList(
            "SELECT revision,deleted_at FROM journals WHERE id=? AND identity_user_id=? FOR UPDATE",
            journalId, owner.value,
        ).singleOrNull() ?: throw JournalNotFoundException()
        if (row["deleted_at"] != null) throw JournalDeletedException(journalId, (row["revision"] as Number).toLong())
    }
}
