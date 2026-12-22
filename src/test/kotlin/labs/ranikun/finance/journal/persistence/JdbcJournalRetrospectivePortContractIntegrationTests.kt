package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.TestcontainersConfiguration
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalRetrospective
import labs.ranikun.finance.journal.application.JournalRetrospectivePort
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import java.time.ZoneOffset
import java.util.UUID

/** PostgreSQL(Testcontainers) 기준 구현에서 [JournalRetrospectivePortContractTests]를 돌린다. Docker가 없으면 시험이 실패한다. */
@SpringBootTest
@Import(TestcontainersConfiguration::class)
@ActiveProfiles("test")
class JdbcJournalRetrospectivePortContractIntegrationTests : JournalRetrospectivePortContractTests() {

    @Autowired
    lateinit var retrospectivePort: JournalRetrospectivePort

    @Autowired
    lateinit var jdbcTemplate: JdbcTemplate

    override val port: JournalRetrospectivePort get() = retrospectivePort

    override fun prepareStore() {
        jdbcTemplate.update("DELETE FROM journal_idempotency_records")
        jdbcTemplate.update("DELETE FROM journals")
    }

    override fun seedJournal(owner: IdentityUserId, journalId: UUID, revision: Long) {
        jdbcTemplate.update(
            """
            INSERT INTO journals (id, identity_user_id, type, occurred_at, occurred_local_at, occurred_time_zone,
                                  created_at, updated_at, revision)
            VALUES (?, ?, 'study', '2026-08-12T05:30:00Z', '2026-08-12T14:30:00', 'Asia/Seoul',
                    '2026-08-12T05:31:00Z', '2026-08-12T05:31:00Z', ?)
            """.trimIndent(),
            journalId, owner.value, revision,
        )
    }

    override fun changeJournal(journalId: UUID, revision: Long, deleted: Boolean) {
        val deletedAt = if (deleted) "CURRENT_TIMESTAMP" else "NULL"
        jdbcTemplate.update("UPDATE journals SET revision = ?, deleted_at = $deletedAt WHERE id = ?", revision, journalId)
    }

    override fun journalRevision(journalId: UUID): Long =
        jdbcTemplate.queryForObject("SELECT revision FROM journals WHERE id = ?", Long::class.java, journalId)!!

    override fun seedRetrospective(retrospective: JournalRetrospective, idempotencyKey: String) {
        val content = retrospective.content
        jdbcTemplate.update(
            """
            INSERT INTO journal_retrospectives
                (id, journal_id, idempotency_key, source_revision, body, outcome_observation, decision_quality,
                 next_check, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            retrospective.retrospectiveId, retrospective.journalId, idempotencyKey, content.sourceRevision, content.body,
            content.outcomeObservation, content.decisionQuality, content.nextCheck,
            retrospective.createdAt.atOffset(ZoneOffset.UTC),
        )
    }
}
