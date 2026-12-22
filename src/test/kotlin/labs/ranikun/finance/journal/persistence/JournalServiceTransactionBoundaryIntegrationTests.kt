package labs.ranikun.finance.journal.persistence

import com.zaxxer.hikari.HikariDataSource
import labs.ranikun.finance.TestcontainersConfiguration
import labs.ranikun.finance.identity.application.CurrentUserPort
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalLifecycleService
import labs.ranikun.finance.journal.application.JournalRetrospectiveService
import labs.ranikun.finance.journal.application.JournalUpdateService
import labs.ranikun.finance.journal.application.RetrospectiveContent
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/**
 * 트랜잭션 경계가 서비스가 아니라 PostgreSQL 구현에 있어도, 서비스로 들어온 요청이 전과 같이 모두 쓰이거나 모두 취소되는지 확인한다.
 * 뒤쪽 쓰기를 DB 트리거로 실패시켜 앞쪽 쓰기가 실제로 되돌려지는지 본다.
 */
@SpringBootTest
@Import(TestcontainersConfiguration::class, JournalServiceTransactionBoundaryIntegrationTests.ObservedUserConfiguration::class)
@ActiveProfiles("test")
class JournalServiceTransactionBoundaryIntegrationTests {

    @Autowired lateinit var updates: JournalUpdateService
    @Autowired lateinit var lifecycle: JournalLifecycleService
    @Autowired lateinit var retrospectives: JournalRetrospectiveService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var dataSource: HikariDataSource
    @Autowired lateinit var user: ObservedUser

    private val id = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e3")

    @BeforeEach
    fun seed() {
        user.transactionActive.clear()
        user.connectionsInUse.clear()
        jdbc.update("DELETE FROM journal_idempotency_records")
        jdbc.update("DELETE FROM journals")
        jdbc.update(
            "INSERT INTO journals (id, identity_user_id, type, occurred_at, occurred_local_at, occurred_time_zone, " +
                "created_at, updated_at, revision) VALUES (?, 'boundary-user', 'study', now(), LOCALTIMESTAMP, 'UTC', now(), now(), 0)",
            id,
        )
        jdbc.update("INSERT INTO study_journals (journal_id, journal_type, title, key_content) VALUES (?, 'study', 'before', 'before')", id)
        jdbc.update("INSERT INTO study_open_questions (study_journal_id, position, question) VALUES (?, 0, 'before')", id)
        jdbc.execute("CREATE FUNCTION tck_fail() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''forced''; END'")
    }

    @AfterEach
    fun dropTriggers() {
        jdbc.execute("DROP FUNCTION tck_fail() CASCADE")
    }

    @Test
    fun failedLastWriteOfAnEditRollsBackTheContentWrittenBefore() {
        failWrites("UPDATE", "journals")

        assertThatThrownBy {
            updates.update(
                id,
                mapOf(
                    "expectedRevision" to 0,
                    "fields" to mapOf("title" to "after", "keyContent" to "after", "openQuestions" to listOf("after")),
                ),
            )
        }.rootCause().hasMessageContaining("forced")

        assertThat(jdbc.queryForObject("SELECT title FROM study_journals WHERE journal_id = ?", String::class.java, id)).isEqualTo("before")
        assertThat(jdbc.queryForList("SELECT question FROM study_open_questions", String::class.java)).containsExactly("before")
        assertNothingLeftOpen()
    }

    @Test
    fun failedTransitionAndRetrospectiveLeaveTheJournalUnchanged() {
        failWrites("UPDATE", "journals")
        failWrites("INSERT", "journal_retrospectives")

        assertThatThrownBy { lifecycle.transition(id, mapOf("expectedRevision" to 0), restore = false) }
            .rootCause().hasMessageContaining("forced")
        // 회고 오류에는 DB 진단 내용이 붙지 않아야 한다(본문이 로그에 남지 않게).
        assertThatThrownBy { retrospectives.append(id, "k", RetrospectiveContent(0, "body", null, null, null)) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasNoCause()

        assertThat(jdbc.queryForObject("SELECT revision FROM journals WHERE deleted_at IS NULL", Long::class.java)).isZero()
        assertNothingLeftOpen()
    }

    @Test
    fun servicesHoldNoTransactionOrConnectionOutsideTheStore() {
        updates.update(
            id,
            mapOf("expectedRevision" to 0, "fields" to mapOf("title" to "t", "keyContent" to "k", "openQuestions" to emptyList<String>())),
        )
        retrospectives.append(id, "k", RetrospectiveContent(1, "body", null, null, null))
        lifecycle.transition(id, mapOf("expectedRevision" to 1), restore = false)

        assertThat(user.transactionActive).containsExactly(false, false, false)
        assertThat(user.connectionsInUse).containsExactly(0, 0, 0)
    }

    private fun failWrites(operation: String, table: String) =
        jdbc.execute("CREATE TRIGGER tck_fail BEFORE $operation ON $table FOR EACH ROW EXECUTE FUNCTION tck_fail()")

    private fun assertNothingLeftOpen() = assertThat(dataSource.hikariPoolMXBean.activeConnections).isZero()

    /** 서비스가 저장소를 부르기 직전에 사용자를 확인하는 순간의 트랜잭션과 연결 상태를 기록한다. */
    class ObservedUser(private val dataSource: HikariDataSource) : CurrentUserPort {
        val transactionActive = ArrayList<Boolean>()
        val connectionsInUse = ArrayList<Int>()

        override fun currentUserId(): IdentityUserId {
            transactionActive.add(TransactionSynchronizationManager.isActualTransactionActive())
            connectionsInUse.add(dataSource.hikariPoolMXBean.activeConnections)
            return IdentityUserId("boundary-user")
        }
    }

    @TestConfiguration
    class ObservedUserConfiguration {
        @Bean
        @Primary
        fun observedUser(dataSource: HikariDataSource) = ObservedUser(dataSource)
    }
}
