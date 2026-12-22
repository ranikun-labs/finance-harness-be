package labs.ranikun.finance.journal.application

import labs.ranikun.finance.journal.domain.JournalIdempotencyRecord
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import labs.ranikun.finance.identity.application.IdentityUserId
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class JournalIdempotencyRecovery(
    private val idempotencyStore: JournalIdempotencyRepository,
    private val journalCreateUnitPort: JournalCreateUnitPort,
) {

    @Transactional
    fun find(owner: IdentityUserId, idempotencyKey: String, fingerprint: String): JournalIdempotencyRecord? {
        val winner = idempotencyStore.find(owner, JOURNAL_CREATE_OPERATION, idempotencyKey) ?: return null
        if (winner.requestFingerprint != fingerprint) throw IdempotencyKeyReusedException()
        journalCreateUnitPort.requireActiveForReplay(owner, winner.journalId)
        return winner
    }
}
