package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.TestcontainersConfiguration
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalDeletedListPort
import labs.ranikun.finance.journal.application.JournalDeletedRecord
import labs.ranikun.finance.journal.application.JournalLifecycleTarget
import labs.ranikun.finance.journal.application.JournalMutationUnitPort
import labs.ranikun.finance.journal.application.JournalTransitionUnitRequest
import labs.ranikun.finance.journal.application.JournalTransitionUnitResult
import org.assertj.core.api.Assertions.assertThat
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** PostgreSQL(Testcontainers) 기준 구현에서 [JournalDeletedListPortContractTests]를 돌린다. Docker가 없으면 시험이 실패한다. */
@SpringBootTest
@Import(TestcontainersConfiguration::class)
@ActiveProfiles("test")
class JdbcJournalDeletedListPortContractIntegrationTests : JournalDeletedListPortContractTests() {

    @Autowired
    lateinit var deletedListPort: JournalDeletedListPort

    @Autowired
    lateinit var mutationUnitPort: JournalMutationUnitPort

    @Autowired
    lateinit var jdbcTemplate: JdbcTemplate

    override val port: JournalDeletedListPort get() = deletedListPort

    override fun prepareStore() {
        jdbcTemplate.update("DELETE FROM journal_idempotency_records")
        jdbcTemplate.update("DELETE FROM study_open_questions")
        jdbcTemplate.update("DELETE FROM study_journals")
        jdbcTemplate.update("DELETE FROM investment_journals")
        jdbcTemplate.update("DELETE FROM journals")
    }

    override fun seedDeleted(owner: IdentityUserId, record: JournalDeletedRecord) =
        insert(owner, record.journalId, record.type, record.revision, record.deletedAt)

    override fun seedActive(owner: IdentityUserId, journalId: UUID) = insert(owner, journalId, "study", 0, null)

    /** 실제 복구 경로로 되돌려, 복구된 저널이 삭제 목록에서 빠지는 것까지 확인한다. */
    override fun restore(owner: IdentityUserId, record: JournalDeletedRecord) {
        val request = JournalTransitionUnitRequest(owner, record.journalId, record.revision, JournalLifecycleTarget.ACTIVE)
        assertThat(mutationUnitPort.transition(request)).isEqualTo(JournalTransitionUnitResult.Applied(record.revision + 1))
    }

    override fun delete(owner: IdentityUserId, journalId: UUID, expectedRevision: Long) {
        val request = JournalTransitionUnitRequest(owner, journalId, expectedRevision, JournalLifecycleTarget.DELETED)
        assertThat(mutationUnitPort.transition(request)).isEqualTo(JournalTransitionUnitResult.Applied(expectedRevision + 1))
    }

    private fun insert(owner: IdentityUserId, journalId: UUID, type: String, revision: Long, deletedAt: Instant?) {
        jdbcTemplate.update(
            """
            INSERT INTO journals (id, identity_user_id, type, occurred_at, occurred_local_at, occurred_time_zone,
                                  created_at, updated_at, revision, deleted_at)
            VALUES (?, ?, ?, '2026-08-12T05:30:00Z', '2026-08-12T14:30:00', 'Asia/Seoul',
                    '2026-08-12T05:31:00Z', '2026-08-12T05:31:00Z', ?, ?::timestamptz)
            """.trimIndent(),
            journalId, owner.value, type, revision, deletedAt?.atOffset(ZoneOffset.UTC),
        )
    }
}
