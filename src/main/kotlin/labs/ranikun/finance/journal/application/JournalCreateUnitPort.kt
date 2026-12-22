package labs.ranikun.finance.journal.application

import labs.ranikun.finance.identity.application.IdentityUserId
import java.util.UUID

const val JOURNAL_CREATE_OPERATION = "journal.create.v1"

class IdempotencyKeyReusedException : RuntimeException(
    "Idempotency key was already used for a different request.",
)

/**
 * 저널 생성의 "한 생성 단위" 포트. 저널 본문 저장과 멱등성 기록 저장을 한 번의 원자적 쓰기로 표현한다.
 *
 * 계약(모든 구현이 지켜야 한다. 공통 계약 시험 `JournalCreateUnitPortContractTests`를 JPA·DynamoDB 구현이 함께 통과한다):
 * - 생성됨([JournalCreateUnitResult.Created])이면 본문과 멱등성 기록이 **둘 다** 남는다.
 * - 실패하면 둘 다 **없다**. 중간 실패 뒤 본문만 또는 기록만 남는 상태는 어떤 구현에서도 허용하지 않는다.
 * - 같은 소유자·키의 기록이 있고 지문이 같으면 기존 journalId를 돌려준다([Replayed]). 새 저널을 만들지 않는다.
 *   응답 유실 재시도가 여기에 해당하며, 재시도는 같은 결과를 받아야 한다.
 *   지문이 같아도 기존 저널이 삭제됐으면 [Replayed]로 돌려주지 말고 `JournalDeletedException`을 던진다.
 * - 같은 키인데 지문이 다르면 [Conflict]. 기존 journalId는 노출하지 않는다.
 * - 같은 키 동시 생성의 패자 처리는 두 층으로 나뉜다.
 *   1) 포트: 유일 제약 위반이 나면 예외를 그대로 전파하고 자기 쓰기를 롤백한다. 포트는 패자에게 Replayed/Conflict를 만들지 않는다.
 *   2) 서비스([JournalCreateApplicationService]): 그 예외를 받아 롤백이 끝난 뒤 승자를 조회한다.
 *      지문이 같으면 Replayed, 다르면 Conflict(예외)로 바꾼다. 승자가 없으면 실패로 끝낸다.
 *   따라서 포트가 돌려주는 Replayed/Conflict는 이번 호출이 본 기존 기록의 결과이고,
 *   동시 패자의 최종 결과는 서비스가 정한다. 정확히 한 건만 [Created]가 된다.
 *
 * 구현 책임: 원자성은 구현(저장소)이 진다. 호출자는 두 저장소 쓰기를 따로 묶지 않는다.
 * 본문과 멱등성 기록을 서로 다른 저장소에 두는 혼합 조합은 이 계약을 만족할 수 없으므로 포트를 제공하지 않는다.
 */
interface JournalCreateUnitPort {

    fun create(request: JournalCreateUnitRequest): JournalCreateUnitResult
}

data class JournalCreateUnitRequest(
    val owner: IdentityUserId,
    val idempotencyKey: String,
    val requestFingerprint: String,
    val command: JournalCreateCommand,
)

sealed interface JournalCreateUnitResult {

    /** 이번 호출이 본문과 멱등성 기록을 함께 만들었다. */
    data class Created(val journalId: UUID) : JournalCreateUnitResult

    /** 같은 요청의 기존 결과다. 새로 쓰지 않았다. */
    data class Replayed(val journalId: UUID) : JournalCreateUnitResult

    /** 같은 키가 다른 내용에 쓰였다. 기존 journalId를 담지 않는다. */
    object Conflict : JournalCreateUnitResult
}
