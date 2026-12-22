package labs.ranikun.finance.journal.application

import labs.ranikun.finance.journal.persistence.JournalIdempotencyNamespaceViolationException
import org.assertj.core.api.Assertions.assertThat
import org.hibernate.exception.ConstraintViolationException
import org.junit.jupiter.api.Test
import java.sql.SQLException
import org.springframework.dao.DataIntegrityViolationException

class JournalIdempotencyConstraintViolationDetectorTests {

    private val detector = JournalIdempotencyConstraintViolationDetector()

    @Test
    fun recognisesStorageNeutralNamespaceViolation() {
        assertThat(detector.isNamespaceUniqueViolation(JournalIdempotencyNamespaceViolationException())).isTrue()
    }

    @Test
    fun recognisesNamespaceViolationWrappedInCauseChain() {
        val wrapped = DataIntegrityViolationException("wrapper", JournalIdempotencyNamespaceViolationException())

        assertThat(detector.isNamespaceUniqueViolation(wrapped)).isTrue()
    }

    @Test
    fun recognisesHibernateNamespaceConstraintAsBefore() {
        val hibernate = ConstraintViolationException(
            "unique violation",
            SQLException("unique violation"),
            JournalIdempotencyConstraintViolationDetector.NAMESPACE_CONSTRAINT,
        )

        assertThat(detector.isNamespaceUniqueViolation(DataIntegrityViolationException("wrapper", hibernate))).isTrue()
    }

    @Test
    fun ignoresHibernateConstraintWithOtherName() {
        val hibernate = ConstraintViolationException("fk", SQLException("fk"), "fk_journal_idempotency_records_journal")

        assertThat(detector.isNamespaceUniqueViolation(DataIntegrityViolationException("wrapper", hibernate))).isFalse()
    }

    @Test
    fun ignoresUnrelatedDataIntegrityViolation() {
        assertThat(detector.isNamespaceUniqueViolation(DataIntegrityViolationException("not idempotency"))).isFalse()
    }
}
