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
 * 중복은 이 의미로 드러나야 한다: 같은 owner·operation·key 재저장은 실패하고, 호출자가 재조회로 복구할 수 있도록
 * namespace 유일 위반으로 식별 가능해야 한다. DynamoDB 구현은 같은 의미로 변환해야 한다.
 * TODO: 도메인 예외로의 전환은 DynamoDB 슬라이스에서 정한다.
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
