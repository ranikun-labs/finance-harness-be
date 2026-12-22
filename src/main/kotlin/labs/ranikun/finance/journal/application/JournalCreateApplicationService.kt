package labs.ranikun.finance.journal.application

import labs.ranikun.finance.identity.application.CurrentUserPort
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import java.util.UUID

class IdempotencyWinnerNotFoundException(cause: Throwable) : IllegalStateException(
    "Namespace unique violation had no committed idempotency winner",
    cause,
)

@Service
class JournalCreateApplicationService(
    private val currentUserPort: CurrentUserPort,
    private val journalCreateFingerprint: JournalCreateFingerprint,
    private val journalCreateUnitPort: JournalCreateUnitPort,
    private val journalIdempotencyRecovery: JournalIdempotencyRecovery,
    private val constraintViolationDetector: JournalIdempotencyConstraintViolationDetector,
) {

    fun create(command: JournalCreateCommand, idempotencyKey: String): UUID {
        val owner = currentUserPort.currentUserId()
        val requestFingerprint = journalCreateFingerprint.calculate(command)

        return try {
            val result = journalCreateUnitPort.create(
                JournalCreateUnitRequest(
                    owner = owner,
                    idempotencyKey = idempotencyKey,
                    requestFingerprint = requestFingerprint,
                    command = command,
                ),
            )
            when (result) {
                is JournalCreateUnitResult.Created -> result.journalId
                is JournalCreateUnitResult.Replayed -> result.journalId
                JournalCreateUnitResult.Conflict -> throw IdempotencyKeyReusedException()
            }
        } catch (exception: DataIntegrityViolationException) {
            if (!constraintViolationDetector.isNamespaceUniqueViolation(exception)) {
                throw exception
            }

            val winner = journalIdempotencyRecovery.find(owner, idempotencyKey, requestFingerprint)
                ?: throw IdempotencyWinnerNotFoundException(exception)
            if (winner.requestFingerprint != requestFingerprint) {
                throw IdempotencyKeyReusedException()
            }
            winner.journalId
        }
    }
}
