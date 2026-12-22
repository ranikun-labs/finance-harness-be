package labs.ranikun.finance.journal.application

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.domain.JournalAction
import labs.ranikun.finance.journal.domain.JournalEmotion
import labs.ranikun.finance.journal.domain.JournalType
import java.util.UUID

/** 저널 리비전의 최댓값(JavaScript 안전 정수). 이 값에 도달한 저널은 더 이상 바꿀 수 없다. */
const val JOURNAL_MAX_REVISION = 9007199254740991L

/**
 * 이미 있는 저널의 수정·삭제·복구를 "한 변경 단위"로 표현하는 포트.
 * 현재 상태 확인, 리비전 비교, 쓰기를 구현이 원자적으로 처리한다. 잠금이나 조건부 쓰기 같은 수단은 드러내지 않는다.
 *
 * 계약(모든 구현이 지켜야 한다. 공통 계약 시험 `JournalMutationUnitPortContractTests`를 통과해야 한다):
 * - 적용되면 내용과 리비전(+1)이 **함께** 바뀐다. 적용되지 않으면(예외 포함) 아무것도 바뀌지 않는다.
 * - 같은 기대 리비전으로 동시에 들어온 변경은 최대 한 건만 적용된다.
 * - 없는 저널과 남의 저널은 구분하지 않고 NotFound다. NotFound는 리비전 충돌보다 먼저 판정한다.
 * - 리비전이 [JOURNAL_MAX_REVISION]이면 새 변경은 리비전 충돌이다.
 */
interface JournalMutationUnitPort {

    /**
     * 활성 저널의 본문을 바꾼다. 삭제된 저널은 NotFound다.
     *
     * 판정 순서는 고정이다: 저널 없음 → [JournalEditChange.expectedRevision] → 리비전 충돌 →
     * [JournalEditChange.contentFor] → 쓰기. 앞 단계에서 끝나면 뒤 단계는 호출하지 않는다.
     */
    fun edit(request: JournalEditUnitRequest): JournalEditUnitResult

    /**
     * 저널을 삭제하거나 복구한다.
     *
     * 이미 원하는 상태이고 현재 리비전이 기대 리비전 + 1이면 응답 유실 재시도로 보고
     * 다시 쓰지 않은 채 [JournalTransitionUnitResult.AlreadyInState]를 돌려준다.
     * 이미 원하는 상태인데 그 밖의 리비전이면 리비전 충돌이다.
     */
    fun transition(request: JournalTransitionUnitRequest): JournalTransitionUnitResult
}

data class JournalEditUnitRequest(
    val owner: IdentityUserId,
    val journalId: UUID,
    val change: JournalEditChange,
)

/**
 * 수정 내용. 입력 검증이 저널 존재·리비전·저장된 유형 확인 뒤에 일어나야 하므로 값이 아니라 함수로 넘긴다.
 *
 * 두 함수는 부작용이 없는 순수 함수여야 한다. 구현이 쓰기 경합으로 처음부터 다시 판정하면 여러 번 호출될 수 있다.
 * 던진 예외는 구현이 감싸거나 바꾸지 않고 그대로 전파하며, 이때 아무것도 쓰지 않는다.
 */
interface JournalEditChange {

    /** 호출자가 보고 있던 리비전. 활성 저널이 있을 때만 호출된다. */
    fun expectedRevision(): Long

    /** 저장된 유형에 맞는 새 본문. 리비전이 일치할 때만 호출된다. 다른 유형의 본문을 돌려주면 구현이 거부한다. */
    fun contentFor(type: JournalType): JournalEditContent
}

/** 수정으로 통째로 바뀌는 본문. 소유자·유형·기록 시각은 바꿀 수 없으므로 담지 않는다. */
sealed interface JournalEditContent {

    val type: JournalType

    data class Investment(
        val assetName: String,
        val action: JournalAction,
        val reasoning: String,
        val emotion: JournalEmotion?,
    ) : JournalEditContent {
        override val type: JournalType get() = JournalType.INVESTMENT
    }

    data class Study(
        val title: String,
        val keyContent: String,
        val openQuestions: List<String>,
    ) : JournalEditContent {
        override val type: JournalType get() = JournalType.STUDY
    }
}

sealed interface JournalEditUnitResult {

    /** 본문을 바꿨다. [revision]은 바뀐 뒤의 값이다. */
    data class Applied(val revision: Long) : JournalEditUnitResult

    object RevisionConflict : JournalEditUnitResult

    object NotFound : JournalEditUnitResult
}

enum class JournalLifecycleTarget { ACTIVE, DELETED }

data class JournalTransitionUnitRequest(
    val owner: IdentityUserId,
    val journalId: UUID,
    val expectedRevision: Long,
    val target: JournalLifecycleTarget,
)

sealed interface JournalTransitionUnitResult {

    /** 이번 호출이 상태를 바꿨다. [revision]은 바뀐 뒤의 값이다. */
    data class Applied(val revision: Long) : JournalTransitionUnitResult

    /** 이미 원하는 상태다. 이번 호출은 쓰지 않았다. [revision]은 현재 값이다. */
    data class AlreadyInState(val revision: Long) : JournalTransitionUnitResult

    object RevisionConflict : JournalTransitionUnitResult

    object NotFound : JournalTransitionUnitResult
}
