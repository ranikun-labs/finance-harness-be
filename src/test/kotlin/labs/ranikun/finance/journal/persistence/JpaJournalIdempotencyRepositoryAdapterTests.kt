package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.TestcontainersConfiguration
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import java.util.UUID

@SpringBootTest
@Import(TestcontainersConfiguration::class)
@ActiveProfiles("test")
class JpaJournalIdempotencyRepositoryAdapterTests : JournalIdempotencyRepositoryContractTests() {

    @Autowired
    override lateinit var repository: JournalIdempotencyRepository

    @Autowired
    lateinit var jdbcTemplate: JdbcTemplate

    @BeforeEach
    fun clearRows() {
        jdbcTemplate.update("DELETE FROM journal_idempotency_records")
        jdbcTemplate.update("DELETE FROM study_open_questions")
        jdbcTemplate.update("DELETE FROM study_journals")
        jdbcTemplate.update("DELETE FROM investment_journals")
        jdbcTemplate.update("DELETE FROM journals")
    }

    override fun seedJournal(journalId: UUID) {
        jdbcTemplate.update(
            """
            INSERT INTO journals (id, identity_user_id, type, occurred_at, occurred_local_at,
                                  occurred_time_zone, created_at, updated_at)
            VALUES (?, 'contract-user-a', 'investment', now(), now()::timestamp, 'Asia/Seoul', now(), now())
            """.trimIndent(),
            journalId,
        )
    }
}
