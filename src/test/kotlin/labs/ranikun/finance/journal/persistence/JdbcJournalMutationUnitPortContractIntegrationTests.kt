package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.TestcontainersConfiguration
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalEditContent
import labs.ranikun.finance.journal.application.JournalMutationUnitPort
import labs.ranikun.finance.journal.domain.JournalAction
import labs.ranikun.finance.journal.domain.JournalEmotion
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import java.util.UUID

/** PostgreSQL(Testcontainers) 기준 구현에서 [JournalMutationUnitPortContractTests]를 돌린다. Docker가 없으면 시험이 실패한다. */
@SpringBootTest
@Import(TestcontainersConfiguration::class)
@ActiveProfiles("test")
class JdbcJournalMutationUnitPortContractIntegrationTests : JournalMutationUnitPortContractTests() {

    @Autowired
    lateinit var mutationUnitPort: JournalMutationUnitPort

    @Autowired
    lateinit var jdbcTemplate: JdbcTemplate

    override val port: JournalMutationUnitPort get() = mutationUnitPort

    override fun prepareStore() {
        jdbcTemplate.update("DELETE FROM journal_idempotency_records")
        jdbcTemplate.update("DELETE FROM study_open_questions")
        jdbcTemplate.update("DELETE FROM study_journals")
        jdbcTemplate.update("DELETE FROM investment_journals")
        jdbcTemplate.update("DELETE FROM journals")
    }

    override fun seed(owner: IdentityUserId, journalId: UUID, content: JournalEditContent, revision: Long) {
        jdbcTemplate.update(
            """
            INSERT INTO journals (id, identity_user_id, type, occurred_at, occurred_local_at, occurred_time_zone,
                                  created_at, updated_at, revision)
            VALUES (?, ?, ?, '2026-08-12T05:30:00Z', '2026-08-12T14:30:00', 'Asia/Seoul',
                    '2026-08-12T05:31:00Z', '2026-08-12T05:31:00Z', ?)
            """.trimIndent(),
            journalId, owner.value, content.type.wireValue, revision,
        )
        when (content) {
            is JournalEditContent.Investment -> jdbcTemplate.update(
                "INSERT INTO investment_journals VALUES (?, 'investment', ?, ?, ?, ?)",
                journalId, content.assetName, content.action.wireValue, content.reasoning, content.emotion?.wireValue,
            )

            is JournalEditContent.Study -> {
                jdbcTemplate.update("INSERT INTO study_journals VALUES (?, 'study', ?, ?)", journalId, content.title, content.keyContent)
                content.openQuestions.forEachIndexed { position, question ->
                    jdbcTemplate.update("INSERT INTO study_open_questions VALUES (?, ?, ?)", journalId, position, question)
                }
            }
        }
    }

    override fun stored(journalId: UUID): StoredJournal {
        val root = jdbcTemplate.queryForMap("SELECT type, revision, deleted_at FROM journals WHERE id = ?", journalId)
        val content = if (root["type"] == "investment") {
            jdbcTemplate.query(
                "SELECT asset_name, action, reasoning, emotion FROM investment_journals WHERE journal_id = ?",
                { rs, _ ->
                    JournalEditContent.Investment(
                        assetName = rs.getString("asset_name"),
                        action = JournalAction.fromWire(rs.getString("action")),
                        reasoning = rs.getString("reasoning"),
                        emotion = rs.getString("emotion")?.let(JournalEmotion::fromWire),
                    )
                },
                journalId,
            ).single()
        } else {
            val questions = jdbcTemplate.query(
                "SELECT question FROM study_open_questions WHERE study_journal_id = ? ORDER BY position",
                { rs, _ -> rs.getString("question") },
                journalId,
            )
            jdbcTemplate.query(
                "SELECT title, key_content FROM study_journals WHERE journal_id = ?",
                { rs, _ -> JournalEditContent.Study(rs.getString("title"), rs.getString("key_content"), questions) },
                journalId,
            ).single()
        }
        return StoredJournal(root["revision"] as Long, root["deleted_at"] != null, content)
    }

    /** 루트 행의 리비전 갱신이 마지막 쓰기다. 임시 제약으로 그 쓰기만 실패시켜 앞선 본문 쓰기의 롤백을 본다. */
    override fun whileFinalWriteFails(block: () -> Unit) {
        jdbcTemplate.execute("ALTER TABLE journals ADD CONSTRAINT tck_final_write_fails CHECK (revision < 1)")
        try {
            block()
        } finally {
            jdbcTemplate.execute("ALTER TABLE journals DROP CONSTRAINT tck_final_write_fails")
        }
    }
}
