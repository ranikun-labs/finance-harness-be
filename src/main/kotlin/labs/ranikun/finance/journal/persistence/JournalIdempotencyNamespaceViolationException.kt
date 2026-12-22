package labs.ranikun.finance.journal.persistence

import org.springframework.dao.DataIntegrityViolationException

/**
 * 같은 owner·operation·key 기록이 이미 있어 재저장이 거절됐음을 저장소와 무관하게 나타낸다.
 * JPA 어댑터는 Hibernate 제약 위반을, DynamoDB 어댑터는 조건부 쓰기 실패를 이 예외로 바꾼다.
 * 메시지와 원인에는 키·요청 본문·저장 항목 내용을 넣지 않는다.
 */
class JournalIdempotencyNamespaceViolationException : DataIntegrityViolationException(MESSAGE) {
    companion object {
        const val MESSAGE = "Journal idempotency namespace already has a record."
    }
}
