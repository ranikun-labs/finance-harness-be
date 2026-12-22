package labs.ranikun.finance.journal.web

import labs.ranikun.finance.journal.application.JournalIdempotencyRecovery
import org.assertj.core.api.Assertions.assertThat
import org.mockito.Mockito
import org.springframework.test.util.AopTestUtils

/**
 * 패자 복구([JournalIdempotencyRecovery])가 요청 중 호출됐는지 호출 기록으로 본다.
 * 메서드 이름을 비교하지 않는다. value class 인자가 있으면 컴파일된 이름이 바뀌어(예: `find-2-t9ulE`) 이름 비교가 맞지 않는다.
 * Spring 트랜잭션 프록시가 감싸면 mockingDetails가 빈 결과를 줄 수 있으므로, 프록시를 벗겨 실제 spy를 얻은 뒤 mock 여부를 먼저 확인한다.
 */
internal fun clearRecoveryInvocations(recovery: JournalIdempotencyRecovery) {
    val spy = AopTestUtils.getUltimateTargetObject<JournalIdempotencyRecovery>(recovery)
    assertThat(Mockito.mockingDetails(spy).isMock).isTrue()
    Mockito.clearInvocations(spy)
}

internal fun assertNoRecoveryInvocations(recovery: JournalIdempotencyRecovery) {
    val spy = AopTestUtils.getUltimateTargetObject<JournalIdempotencyRecovery>(recovery)
    val details = Mockito.mockingDetails(spy)
    assertThat(details.isMock).isTrue()
    assertThat(details.invocations).isEmpty()
}
