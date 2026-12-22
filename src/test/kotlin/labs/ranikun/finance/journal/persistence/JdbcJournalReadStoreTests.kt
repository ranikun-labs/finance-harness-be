package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.TestcontainersConfiguration
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalLifecycleTarget
import labs.ranikun.finance.journal.application.JournalMutationUnitPort
import labs.ranikun.finance.journal.application.JournalReadStore
import labs.ranikun.finance.journal.application.JournalTransitionUnitRequest
import labs.ranikun.finance.journal.application.JournalTransitionUnitResult
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

@SpringBootTest
@Import(TestcontainersConfiguration::class)
@ActiveProfiles("test")
class JdbcJournalReadStoreTests : JournalReadStoreContractTests() {

    @Autowired
    override lateinit var store: JournalReadStore

    @Autowired
    lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    lateinit var mutationUnitPort: JournalMutationUnitPort

    @BeforeEach
    fun clearRows() {
        jdbcTemplate.update("DELETE FROM journal_retrospectives")
        jdbcTemplate.update("DELETE FROM journal_idempotency_records")
        jdbcTemplate.update("DELETE FROM study_open_questions")
        jdbcTemplate.update("DELETE FROM study_journals")
        jdbcTemplate.update("DELETE FROM investment_journals")
        jdbcTemplate.update("DELETE FROM journals")
    }

    /**
     * java.sql.Timestamp는 율리우스력 전환을 거쳐 옛 날짜(기원전·1582년 이전)가 며칠 밀린다.
     * 그래서 java.time 값을 그대로 넘긴다. timestamptz는 UTC 오프셋 값, 현지 시각은 zone 없는 LocalDateTime이다.
     */
    private fun insertJournal(owner: String, id: UUID, type: String, occurredAt: Instant) {
        jdbcTemplate.update(
            """
            INSERT INTO journals (id, identity_user_id, type, occurred_at, occurred_local_at,
                                  occurred_time_zone, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, 'Asia/Seoul', now(), now())
            """.trimIndent(),
            id, owner, type,
            occurredAt.atOffset(ZoneOffset.UTC),
            LocalDateTime.ofInstant(occurredAt, ZoneId.of("Asia/Seoul")),
        )
    }

    override fun seedInvestment(owner: String, id: UUID, occurredAt: Instant, assetName: String) {
        insertJournal(owner, id, "investment", occurredAt)
        jdbcTemplate.update(
            "INSERT INTO investment_journals (journal_id, journal_type, asset_name, action, reasoning) VALUES (?, 'investment', ?, 'watching', '근거')",
            id, assetName,
        )
    }

    override fun seedStudy(owner: String, id: UUID, occurredAt: Instant, title: String, questions: List<String>) {
        insertJournal(owner, id, "study", occurredAt)
        jdbcTemplate.update(
            "INSERT INTO study_journals (journal_id, journal_type, title, key_content) VALUES (?, 'study', ?, '핵심')",
            id, title,
        )
        questions.forEachIndexed { index, question ->
            jdbcTemplate.update(
                "INSERT INTO study_open_questions (study_journal_id, position, question) VALUES (?, ?, ?)",
                id, index, question,
            )
        }
    }

    override fun softDelete(id: UUID) {
        jdbcTemplate.update("UPDATE journals SET deleted_at = now() WHERE id = ?", id)
    }

    override fun restore(id: UUID) {
        val row = jdbcTemplate.queryForMap("SELECT identity_user_id, revision FROM journals WHERE id = ?", id)
        val revision = row["revision"] as Long
        val request = JournalTransitionUnitRequest(
            IdentityUserId(row["identity_user_id"] as String), id, revision, JournalLifecycleTarget.ACTIVE,
        )
        check(mutationUnitPort.transition(request) == JournalTransitionUnitResult.Applied(revision + 1)) { "restore failed" }
    }
}
