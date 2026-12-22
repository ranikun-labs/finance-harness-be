package labs.ranikun.finance.journal.application

import labs.ranikun.finance.journal.persistence.JournalIdempotencyNamespaceViolationException
import org.hibernate.exception.ConstraintViolationException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Component

@Component
class JournalIdempotencyConstraintViolationDetector {

    /**
     * 원인 사슬에서 namespace 유일 위반을 찾는다.
     * - 저장소 중립 예외([JournalIdempotencyNamespaceViolationException]): DynamoDB 등 모든 어댑터가 만든다.
     * - Hibernate 제약 이름: 기존 JPA 경로. 이 분기의 동작은 바꾸지 않는다.
     */
    fun isNamespaceUniqueViolation(exception: DataIntegrityViolationException): Boolean =
        generateSequence(exception as Throwable) { it.cause }
            .any { throwable ->
                throwable is JournalIdempotencyNamespaceViolationException ||
                    (throwable is ConstraintViolationException &&
                        throwable.constraintName == NAMESPACE_CONSTRAINT)
            }

    companion object {
        const val NAMESPACE_CONSTRAINT = "uq_journal_idempotency_records_namespace"
    }
}
