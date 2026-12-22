package labs.ranikun.finance.journal.application

import labs.ranikun.finance.identity.application.IdentityUserId
import java.util.UUID

/**
 * 저널에 덧붙이는 회고의 저장과 조회 포트. 잠금이나 조건부 쓰기 같은 저장 수단은 드러내지 않는다.
 *
 * 계약(모든 구현이 지켜야 한다. 공통 계약 시험 `JournalRetrospectivePortContractTests`를 통과해야 한다):
 * - 없는 저널, 남의 저널, 삭제된 저널은 구분하지 않고 "없음"이다. 추가·재생·목록·상세에 모두 적용한다.
 * - 회고를 추가해도 저널의 본문과 리비전은 바뀌지 않는다.
 * - 저장소 오류는 Spring `DataAccessException` 계열로 던진다. 호출자가 이 계열을 잡아 회고 본문이 로그에 남지 않게 한다.
 */
interface JournalRetrospectivePort {

    /**
     * 저널 상태 확인, 재생 판정, 리비전 비교, 추가를 원자적으로 처리한다.
     *
     * 판정 순서는 고정이다: 저널 없음 → 같은 키의 기존 회고(내용이 같으면 재생, 다르면 키 재사용) → 리비전 충돌 → 추가.
     * 그래서 저널이 수정된 뒤에도 같은 요청의 재시도는 처음 저장한 회고를 돌려준다.
     * 같은 저널에 같은 키로 동시에 들어온 요청은 한 건만 추가되고 나머지는 재생이나 키 재사용이 된다.
     */
    fun append(request: JournalRetrospectiveAppendRequest): JournalRetrospectiveAppendResult

    /** 생성 시각 내림차순, 같은 시각이면 ID(부호 없는 바이트 순서) 내림차순으로 최대 [limit]건. 저널이 없으면 null이다. */
    fun list(owner: IdentityUserId, journalId: UUID, limit: Int): List<JournalRetrospective>?

    /** 해당 저널에 속한 회고 한 건. 저널이나 회고가 없으면 null이다. */
    fun detail(owner: IdentityUserId, journalId: UUID, retrospectiveId: UUID): JournalRetrospective?
}

/** [retrospectiveId]는 새로 추가될 때만 쓰인다. 재생이면 처음 저장한 ID를 돌려준다. 생성 시각은 구현이 정한다. */
data class JournalRetrospectiveAppendRequest(
    val owner: IdentityUserId,
    val journalId: UUID,
    val retrospectiveId: UUID,
    val idempotencyKey: String,
    val content: RetrospectiveContent,
)

sealed interface JournalRetrospectiveAppendResult {

    /** 이번 호출이 추가했다. */
    data class Appended(val retrospective: JournalRetrospective) : JournalRetrospectiveAppendResult

    /** 같은 키와 같은 내용이 이미 있다. 이번 호출은 쓰지 않았다. */
    data class Replayed(val retrospective: JournalRetrospective) : JournalRetrospectiveAppendResult

    /** 같은 키가 다른 내용으로 이미 쓰였다. */
    object KeyReused : JournalRetrospectiveAppendResult

    object RevisionConflict : JournalRetrospectiveAppendResult

    object NotFound : JournalRetrospectiveAppendResult
}
