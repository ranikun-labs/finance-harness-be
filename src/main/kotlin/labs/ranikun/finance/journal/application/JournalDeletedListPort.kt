package labs.ranikun.finance.journal.application

import labs.ranikun.finance.identity.application.IdentityUserId
import java.time.Instant
import java.util.UUID

/**
 * 삭제된 저널의 목록을 읽는 포트. 저장 수단은 드러내지 않는다.
 *
 * [JournalReadStore]에 넣지 않는다. 그 포트는 삭제된 저널을 절대 보여주지 않는 계약이고, 구현을 고르는 스위치도 따로 있다.
 *
 * 계약(모든 구현이 지켜야 한다. 공통 계약 시험 `JournalDeletedListPortContractTests`를 통과해야 한다):
 * - 요청한 소유자의 삭제된 저널만 돌려준다. 활성 저널, 복구된 저널, 남의 저널은 나오지 않는다.
 * - 삭제 시각 내림차순, 같은 시각이면 ID(부호 없는 바이트 순서) 내림차순이다.
 * - 저널 본문은 돌려주지 않는다.
 */
interface JournalDeletedListPort {

    /** 최대 [limitPlusOne]건. 호출자는 보여줄 수보다 하나 더 요청해 다음 항목이 있는지 판단한다. */
    fun findDeleted(owner: IdentityUserId, limitPlusOne: Int): List<JournalDeletedRecord>
}

data class JournalDeletedRecord(
    val journalId: UUID,
    val type: String,
    val revision: Long,
    val deletedAt: Instant,
)
