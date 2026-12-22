package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.Instant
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

    private val tableName: String = DynamoDbLocalFixture.newTableName()
    override val repository: JournalIdempotencyRepository = DynamoDbLocalFixture.repositoryFor(tableName)

    override fun seedJournal(journalId: UUID) {
        // DynamoDB 저장소에는 journals 외래키가 없으므로 준비할 행이 없다.
    }

    @Test
    fun roundTripPreservesMicrosecondCreatedAtAndDropsSubMicrosecond() {
        val journalId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000b1")
        val createdAt = Instant.parse("2026-08-12T05:30:00.123456789Z")
        val owner = IdentityUserId("contract-user-time")

        val fingerprint = "v1:sha256:${"b".repeat(64)}"
        repository.save(owner, "journal.create.v1", "contract-time", fingerprint, journalId, createdAt)

        assertThat(repository.find(owner, "journal.create.v1", "contract-time")!!.journalId).isEqualTo(journalId)
        // 어댑터 조회가 아니라 저장된 속성을 직접 읽어 마이크로초 절삭과 속성 이름을 확인한다.
        val raw = DynamoDbLocalFixture.rawItem(
            tableName,
            DynamoDbJournalIdempotencyRepositoryAdapter.partitionKey(owner.value),
            DynamoDbJournalIdempotencyRepositoryAdapter.sortKey("journal.create.v1", "contract-time"),
        )
        assertThat(raw[DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_CREATED_AT]!!.s())
            .isEqualTo("2026-08-12T05:30:00.123456Z")
        assertThat(raw[DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_JOURNAL_ID]!!.s()).isEqualTo(journalId.toString())
        assertThat(raw[DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_REQUEST_FINGERPRINT]!!.s()).isEqualTo(fingerprint)
        assertThat(raw[DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_IDENTITY_USER_ID]!!.s()).isEqualTo(owner.value)
        assertThat(raw[DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_OPERATION]!!.s()).isEqualTo("journal.create.v1")
        assertThat(raw[DynamoDbJournalIdempotencyRepositoryAdapter.ATTR_IDEMPOTENCY_KEY]!!.s()).isEqualTo("contract-time")
    }

    @Test
    fun sameWriteRepeatedWithSameJournalAndFingerprintIsNotAnError() {
        val owner = IdentityUserId("contract-user-self")
        val journalId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e1")
        val fingerprint = "v1:sha256:${"9".repeat(64)}"
        val createdAt = Instant.parse("2026-08-12T05:30:00Z")

        repository.save(owner, "journal.create.v1", "contract-self", fingerprint, journalId, createdAt)
        // 응답 유실 재시도: 같은 저널·같은 지문의 두 번째 쓰기는 자기 쓰기로 보고 예외 없이 끝나야 한다.
        repository.save(owner, "journal.create.v1", "contract-self", fingerprint, journalId, createdAt)

        assertThat(repository.find(owner, "journal.create.v1", "contract-self")!!.journalId).isEqualTo(journalId)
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
            val outcomes = journalIds.zip(futures.map { it.get(60, TimeUnit.SECONDS) })

            // 성공한 스레드(예외 없음)가 쓴 journalId가 저장소에 남은 승자여야 한다.
            val succeeded = outcomes.filter { it.second == null }.map { it.first }
            assertThat(succeeded).hasSize(1)
            val losers = outcomes.mapNotNull { it.second }
            assertThat(losers).hasSize(writers - 1)
            assertThat(losers).allSatisfy { assertThat(it).isInstanceOf(JournalIdempotencyNamespaceViolationException::class.java) }

            val winner = repository.find(owner, operation, key)
            assertThat(winner).isNotNull
            assertThat(winner!!.journalId).isEqualTo(succeeded.single())
        } finally {
            pool.shutdownNow()
        }
    }
}
