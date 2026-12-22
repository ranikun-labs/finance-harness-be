package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * DynamoDB Local로 같은 포트 계약 테스트를 통과시킨다(JPA 서브클래스와 같은 규칙).
 * 저널 행이 없으므로 seedJournal은 아무것도 하지 않는다. journal FK는 이 어댑터가 재현하지 않는다(어댑터 KDoc 참고).
 */
@Tag("real-engine")
class DynamoDbJournalIdempotencyRepositoryAdapterTests : JournalIdempotencyRepositoryContractTests() {

    override val repository: JournalIdempotencyRepository = DynamoDbLocalFixture.newRepository()

    override fun seedJournal(journalId: UUID) {
        // DynamoDB 저장소에는 journals 외래키가 없으므로 준비할 행이 없다.
    }

    @Test
    fun roundTripPreservesMicrosecondCreatedAtAndDropsSubMicrosecond() {
        val journalId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000b1")
        val createdAt = Instant.parse("2026-08-12T05:30:00.123456789Z")
        val owner = IdentityUserId("contract-user-time")

        repository.save(owner, "journal.create.v1", "contract-time", "v1:sha256:${"b".repeat(64)}", journalId, createdAt)

        assertThat(repository.find(owner, "journal.create.v1", "contract-time")!!.journalId).isEqualTo(journalId)
        assertThat(createdAt.truncatedTo(ChronoUnit.MICROS)).isEqualTo(Instant.parse("2026-08-12T05:30:00.123456Z"))
    }

    @Test
    fun findDoesNotRejectUnknownOperationNames() {
        assertThat(repository.find(IdentityUserId("contract-user-x"), "any.unknown.v9", "k#with#hash%pct")).isNull()
    }

    @Test
    fun separatorCharactersInOperationAndKeyDoNotCollide() {
        val owner = IdentityUserId("contract-user-sep")
        val firstId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000c1")
        val secondId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000c2")
        val createdAt = Instant.parse("2026-08-12T05:30:00Z")

        repository.save(owner, "op#a", "key", "v1:sha256:${"c".repeat(64)}", firstId, createdAt)
        repository.save(owner, "op", "a#key", "v1:sha256:${"d".repeat(64)}", secondId, createdAt)

        assertThat(repository.find(owner, "op#a", "key")!!.journalId).isEqualTo(firstId)
        assertThat(repository.find(owner, "op", "a#key")!!.journalId).isEqualTo(secondId)
    }
}

/**
 * 실제 DynamoDB Local 엔진에서 같은 키의 동시 저장 중 정확히 한 쓰기만 이긴다는 것을 확인한다.
 * 패배한 쓰기는 namespace 유일 위반 예외여야 하고, 재조회 결과는 승자의 journalId여야 한다.
 */
@Tag("real-engine")
class DynamoDbJournalIdempotencyConcurrentSaveTests {

    @Test
    fun exactlyOneConcurrentWriterWins() {
        val repository = DynamoDbLocalFixture.newRepository()
        val owner = IdentityUserId("contract-user-race")
        val operation = "journal.create.v1"
        val key = "contract-race"
        val createdAt = Instant.parse("2026-08-12T05:30:00Z")
        val writers = 8
        val journalIds = List(writers) { UUID.randomUUID() }
        val pool = Executors.newFixedThreadPool(writers)
        val start = CountDownLatch(1)
        try {
            val futures = journalIds.map { id ->
                pool.submit(Callable {
                    start.await(30, TimeUnit.SECONDS)
                    runCatching {
                        repository.save(owner, operation, key, "v1:sha256:${"e".repeat(64)}", id, createdAt)
                    }.exceptionOrNull()
                })
            }
            start.countDown()
            val outcomes = futures.map { it.get(60, TimeUnit.SECONDS) }

            val losers = outcomes.filterNotNull()
            assertThat(outcomes.count { it == null }).isEqualTo(1)
            assertThat(losers).hasSize(writers - 1)
            assertThat(losers).allSatisfy { assertThat(it).isInstanceOf(JournalIdempotencyNamespaceViolationException::class.java) }

            val winner = repository.find(owner, operation, key)
            assertThat(winner).isNotNull
            assertThat(journalIds).contains(winner!!.journalId)
        } finally {
            pool.shutdownNow()
        }
    }
}
