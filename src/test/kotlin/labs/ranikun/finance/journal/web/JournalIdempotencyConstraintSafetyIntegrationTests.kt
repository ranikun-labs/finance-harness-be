package labs.ranikun.finance.journal.web

import labs.ranikun.finance.TestcontainersConfiguration
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalCreateCommand
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.application.JournalStore
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.mockito.Mockito
import labs.ranikun.finance.journal.application.JournalIdempotencyRecovery
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID

@AutoConfigureMockMvc
@SpringBootTest
@Import(TestcontainersConfiguration::class, FixedJournalIdTestConfiguration::class, NoWriteJournalStoreTestConfiguration::class)
@ActiveProfiles("test")
class JournalIdempotencyConstraintSafetyIntegrationTests {

    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbcTemplate: JdbcTemplate

    @MockitoSpyBean
    lateinit var journalIdempotencyRecovery: JournalIdempotencyRecovery

    @BeforeEach
    fun clearRows() {
        jdbcTemplate.update("DELETE FROM journal_idempotency_records")
        jdbcTemplate.update("DELETE FROM study_open_questions")
        jdbcTemplate.update("DELETE FROM study_journals")
        jdbcTemplate.update("DELETE FROM investment_journals")
        jdbcTemplate.update("DELETE FROM journals")
        jdbcTemplate.update(
            """
            INSERT INTO journals (
                id, identity_user_id, type, occurred_at, occurred_local_at,
                occurred_time_zone, created_at, updated_at
            ) VALUES (?, 'test-user-rpl-50', 'investment', ?, ?, 'Asia/Seoul', ?, ?)
            """.trimIndent(),
            FIXED_JOURNAL_ID,
            java.sql.Timestamp.from(Instant.parse("2026-08-12T05:30:00Z")),
            java.sql.Timestamp.valueOf(LocalDateTime.of(2026, 8, 12, 14, 30)),
            java.sql.Timestamp.from(Instant.parse("2026-08-12T05:30:00Z")),
            java.sql.Timestamp.from(Instant.parse("2026-08-12T05:30:00Z")),
        )
        jdbcTemplate.update(
            """
            INSERT INTO journal_idempotency_records (
                identity_user_id, operation, idempotency_key, request_fingerprint, journal_id, created_at
            ) VALUES ('another-owner', 'journal.create.v1', 'existing-journal', ?, ?, ?)
            """.trimIndent(),
            "v1:sha256:${"a".repeat(64)}",
            FIXED_JOURNAL_ID,
            java.sql.Timestamp.from(Instant.parse("2026-08-12T05:30:00Z")),
        )
    }

    /**
     * 본문 저장을 아무것도 쓰지 않게 대체해, 실제 JPA 기록 INSERT가 `uq_journal_idempotency_records_journal_id`에 걸리게 한다.
     * 이 제약은 같은 키 중복(namespace)이 아니므로 패자 복구가 호출되면 안 된다. 응답 500만으로는 구분되지 않아 복구 호출도 본다.
     */
    @Test
    fun recordJournalIdUniqueViolationFailsClosedWithoutRecovery() {
        // 요청 전 상호작용을 비워, 이 요청 안에서 find가 호출됐는지만 본다(스파이 초기화 호출과 구분).
        Mockito.clearInvocations(journalIdempotencyRecovery)

        mockMvc.perform(
            post("/finance/journals")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "unrelated-unique")
                .content(
                    """
                    {
                      "type": "investment",
                      "assetName": "ETF",
                      "occurredAt": "2026-08-12T14:30",
                      "timeZone": "Asia/Seoul",
                      "action": "buy",
                      "reasoning": "collision"
                    }
                    """.trimIndent(),
                ),
        )
            .andExpect(status().isInternalServerError)
            .andExpect(jsonPath("$.code").value("internal_error"))
            .andExpect(jsonPath("$.journalId").doesNotExist())

        // value class(IdentityUserId)를 쓰는 매처는 NPE가 나므로 호출 기록을 직접 검사한다.
        val findCalls = Mockito.mockingDetails(journalIdempotencyRecovery).invocations.filter { it.method.name == "find" }
        assertThat(findCalls).isEmpty()
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM journals", Int::class.java)).isEqualTo(1)
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM journal_idempotency_records", Int::class.java))
            .isEqualTo(1)
    }

    companion object {
        val FIXED_JOURNAL_ID: UUID = UUID.fromString("0190e8f0-8a00-7000-8000-000000000010")
    }
}

@TestConfiguration(proxyBeanMethods = false)
class NoWriteJournalStoreTestConfiguration {

    @Bean
    @Primary
    fun noWriteJournalStore(): JournalStore = object : JournalStore {
        // 본문을 쓰지 않는다. 그러면 실패 지점은 기록 INSERT의 journal_id 제약 하나뿐이다.
        override fun save(journalId: UUID, owner: IdentityUserId, command: JournalCreateCommand) = Unit
    }
}

@TestConfiguration(proxyBeanMethods = false)
class FixedJournalIdTestConfiguration {

    @Bean
    @Primary
    fun fixedJournalIdGenerator(): JournalIdGenerator = object : JournalIdGenerator {
        override fun generate(): UUID = JournalIdempotencyConstraintSafetyIntegrationTests.FIXED_JOURNAL_ID
    }
}
