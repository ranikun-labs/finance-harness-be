package labs.ranikun.finance.journal.domain

import labs.ranikun.finance.identity.application.IdentityUserId
import java.time.Instant
import java.util.UUID

data class JournalIdempotencyRecord(
    val requestFingerprint: String,
    val journalId: UUID,
)

/**
 * 멱등성 키 기록 저장소 포트. 구현체(JPA 어댑터, 향후 다른 저장소)는 이 인터페이스 뒤에 숨긴다.
 * 계약(같은 owner·operation·key 조합은 하나만 저장, 없으면 null)은 계약 테스트로 고정한다.
 */
interface JournalIdempotencyRepository {

    fun find(
        owner: IdentityUserId,
        operation: String,
        idempotencyKey: String,
    ): JournalIdempotencyRecord?

    fun save(
        owner: IdentityUserId,
        operation: String,
        idempotencyKey: String,
        requestFingerprint: String,
        journalId: UUID,
        createdAt: Instant,
    )
}
