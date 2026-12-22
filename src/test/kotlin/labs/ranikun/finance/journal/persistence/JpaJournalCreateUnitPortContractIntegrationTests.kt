package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.TestcontainersConfiguration
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalCreateUnitPort
import labs.ranikun.finance.journal.application.JournalDeletedException
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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

    @Autowired
    lateinit var transactionManager: PlatformTransactionManager

    override fun inCallerTransaction(block: () -> Unit) {
        TransactionTemplate(transactionManager).executeWithoutResult { block() }
    }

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

    @Test
    fun replayCheckWithoutACallerTransactionWaitsForAnInFlightDeleteAndSeesIt() {
        val owner = IdentityUserId("tck-user-a")
        val id = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e2")
        insertJournal(owner, id)
        val executor = Executors.newSingleThreadExecutor()
        try {
            lateinit var check: Future<*>
            inCallerTransaction {
                markDeleted(id)
                check = executor.submit { port.requireActiveForReplay(owner, id) }
                // 삭제가 아직 커밋되지 않았으므로 옛 상태로 답하지 않고 행 잠금을 기다려야 한다.
                assertThatThrownBy { check.get(500, TimeUnit.MILLISECONDS) }.isInstanceOf(TimeoutException::class.java)
            }
            assertThatThrownBy { check.get(10, TimeUnit.SECONDS) }.hasCauseInstanceOf(JournalDeletedException::class.java)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun replayCheckKeepsTheJournalLockedUntilTheCallerTransactionEnds() {
        val owner = IdentityUserId("tck-user-a")
        val id = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e1")
        insertJournal(owner, id)
        val otherTransaction = TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }
        val lockElsewhere = {
            otherTransaction.executeWithoutResult {
                jdbcTemplate.queryForList("SELECT id FROM journals WHERE id = ? FOR UPDATE NOWAIT", id)
            }
        }

        inCallerTransaction {
            port.requireActiveForReplay(owner, id)
            // 55P03: 다른 트랜잭션이 행을 잠그고 있다(lock_not_available).
            assertThatThrownBy { lockElsewhere() }
                .rootCause()
                .isInstanceOfSatisfying(SQLException::class.java) { assertThat(it.sqlState).isEqualTo("55P03") }
        }
        lockElsewhere()
    }

    private fun insertJournal(owner: IdentityUserId, id: UUID) {
        jdbcTemplate.update(
            """
            INSERT INTO journals (id, identity_user_id, type, occurred_at, occurred_local_at, occurred_time_zone,
                                  created_at, updated_at, revision)
            VALUES (?, ?, 'investment', '2026-08-12T05:30:00Z', '2026-08-12T14:30:00', 'Asia/Seoul',
                    '2026-08-12T05:31:00Z', '2026-08-12T05:31:00Z', 0)
            """.trimIndent(),
            id, owner.value,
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
