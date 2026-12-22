package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.TestcontainersConfiguration
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalCreateUnitPort
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import java.time.Instant
import java.util.UUID

/**
 * PostgreSQL(Testcontainers) 기준 구현에서 [JournalCreateUnitPortContractTests]를 돌린다. Docker가 없으면 시험이 실패한다.
 * journalId는 테스트용 생성기로 주입해 중간 실패 시험을 결정적으로 만든다.
 */
@SpringBootTest
@Import(TestcontainersConfiguration::class, JpaJournalCreateUnitPortContractIntegrationTests.ControllableIdConfiguration::class)
@ActiveProfiles("test")
class JpaJournalCreateUnitPortContractIntegrationTests : JournalCreateUnitPortContractTests() {

    @Autowired
    lateinit var createUnitPort: JournalCreateUnitPort

    @Autowired
    lateinit var idempotencyRepository: JournalIdempotencyRepository

    @Autowired
    lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    lateinit var idGenerator: ControllableJournalIdGenerator

    @Autowired
    lateinit var recordFailure: ArmedRecordFailure

    override val port: JournalCreateUnitPort get() = createUnitPort
    override val idempotency: JournalIdempotencyRepository get() = idempotencyRepository

    override fun prepareStore() {
        jdbcTemplate.update("DELETE FROM journal_idempotency_records")
        jdbcTemplate.update("DELETE FROM study_open_questions")
        jdbcTemplate.update("DELETE FROM study_journals")
        jdbcTemplate.update("DELETE FROM investment_journals")
        jdbcTemplate.update("DELETE FROM journals")
    }

    override fun failNextRecordWrite(owner: IdentityUserId, idempotencyKey: String) {
        recordFailure.armed = true
    }

    override fun setJournalIdSource(next: () -> UUID) {
        idGenerator.source = next
    }

    override fun journalBodyExists(journalId: UUID): Boolean =
        jdbcTemplate.queryForObject("SELECT COUNT(*) FROM journals WHERE id = ?", Int::class.java, journalId) == 1

    override fun markDeleted(journalId: UUID) {
        jdbcTemplate.update(
            "UPDATE journals SET deleted_at = CURRENT_TIMESTAMP, revision = revision + 1 WHERE id = ?",
            journalId,
        )
    }

    class ControllableJournalIdGenerator : JournalIdGenerator {
        @Volatile
        var source: () -> UUID = { UUID.randomUUID() }

        override fun generate(): UUID = source()
    }

    /** 무장되면 다음 기록 저장을 본문 저장 뒤에 실패시킨다. 그래야 롤백으로 본문이 사라지는지 본다. */
    class ArmedRecordFailure {
        @Volatile
        var armed = false
    }

    @TestConfiguration
    class ControllableIdConfiguration {
        @Bean
        @Primary
        fun controllableJournalIdGenerator(): ControllableJournalIdGenerator = ControllableJournalIdGenerator()

        @Bean
        fun armedRecordFailure(): ArmedRecordFailure = ArmedRecordFailure()

        @Bean
        @Primary
        fun failingOnceIdempotencyRepository(
            @Qualifier("jpaJournalIdempotencyRepositoryAdapter") delegate: JournalIdempotencyRepository,
            armed: ArmedRecordFailure,
        ): JournalIdempotencyRepository = object : JournalIdempotencyRepository by delegate {
            override fun save(
                owner: IdentityUserId,
                operation: String,
                idempotencyKey: String,
                requestFingerprint: String,
                journalId: UUID,
                createdAt: Instant,
            ) {
                if (armed.armed) {
                    armed.armed = false
                    throw IllegalStateException("injected record-side failure")
                }
                delegate.save(owner, operation, idempotencyKey, requestFingerprint, journalId, createdAt)
            }
        }
    }
}
