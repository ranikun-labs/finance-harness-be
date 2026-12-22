package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JOURNAL_CREATE_OPERATION
import labs.ranikun.finance.journal.application.JournalCreateCommand
import labs.ranikun.finance.journal.application.JournalCreateUnitRequest
import labs.ranikun.finance.journal.application.JournalCreateUnitResult
import labs.ranikun.finance.journal.application.JournalDeletedException
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.application.JournalNotFoundException
import labs.ranikun.finance.journal.application.JournalStore
import labs.ranikun.finance.journal.application.ResolvedJournalTime
import labs.ranikun.finance.journal.domain.JournalAction
import labs.ranikun.finance.journal.domain.JournalIdempotencyRecord
import labs.ranikun.finance.journal.domain.JournalIdempotencyRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * 생성 단위 포트의 JPA 구현을 Docker 없이 가짜 저장소로 확인한다.
 * 중간 실패 시 본문·기록이 둘 다 없는지(트랜잭션 롤백)는 실제 엔진 시험에서만 확인할 수 있다.
 */
class JpaJournalCreateUnitAdapterTests {

    private val owner = IdentityUserId("user-96")
    private val key = "journal-key"
    private val fingerprint = "v1:sha256:${"a".repeat(64)}"
    private val journalId = UUID.fromString("0190e8f0-8a00-7000-8000-000000000001")
    private val command = JournalCreateCommand.Investment(
        assetName = "ETF",
        action = JournalAction.BUY,
        reasoning = "thesis",
        emotion = null,
        occurredAt = ResolvedJournalTime(
            occurredAt = Instant.parse("2026-08-12T05:30:00Z"),
            occurredLocalAt = LocalDateTime.of(2026, 8, 12, 14, 30),
            occurredTimeZone = "Asia/Seoul",
        ),
    )

    private val activeRow = mapOf<String, Any?>("revision" to 0L, "deleted_at" to null)

    @Test
    fun newRequestCreatesJournalAndRecordAndReturnsCreated() {
        val journalStore = RecordingJournalStore()
        val idempotencyStore = RecordingIdempotencyStore(null)
        val jdbc = RecordingJdbcTemplate(activeRow)
        val adapter = adapter(RecordingJournalIdGenerator(journalId), journalStore, idempotencyStore, jdbc)

        val result = adapter.create(request(fingerprint))

        assertThat(result).isEqualTo(JournalCreateUnitResult.Created(journalId))
        assertThat(journalStore.calls).isEqualTo(1)
        assertThat(idempotencyStore.saveCalls).isEqualTo(1)
        assertThat(idempotencyStore.savedOwner).isEqualTo(owner)
        assertThat(idempotencyStore.savedKey).isEqualTo(key)
        assertThat(idempotencyStore.savedOperation).isEqualTo(JOURNAL_CREATE_OPERATION)
        assertThat(idempotencyStore.savedFingerprint).isEqualTo(fingerprint)
        assertThat(idempotencyStore.savedJournalId).isEqualTo(journalId)
        assertThat(jdbc.queries).isEmpty()
    }

    @Test
    fun sameFingerprintRetryReplaysExistingJournalWithoutWriting() {
        val journalStore = RecordingJournalStore()
        val idempotencyStore = RecordingIdempotencyStore(JournalIdempotencyRecord(fingerprint, journalId))
        val generator = RecordingJournalIdGenerator()
        val jdbc = RecordingJdbcTemplate(activeRow)
        val adapter = adapter(generator, journalStore, idempotencyStore, jdbc)

        val result = adapter.create(request(fingerprint))

        assertThat(result).isEqualTo(JournalCreateUnitResult.Replayed(journalId))
        assertThat(generator.calls).isZero()
        assertThat(journalStore.calls).isZero()
        assertThat(idempotencyStore.saveCalls).isZero()
        assertThat(jdbc.queries).containsExactly(listOf(journalId, owner.value))
    }

    @Test
    fun differentFingerprintReturnsConflictWithoutExposingExistingJournalId() {
        val journalStore = RecordingJournalStore()
        val idempotencyStore = RecordingIdempotencyStore(JournalIdempotencyRecord(fingerprint, journalId))
        val adapter = adapter(RecordingJournalIdGenerator(), journalStore, idempotencyStore, RecordingJdbcTemplate(activeRow))

        val result = adapter.create(request("v1:sha256:${"b".repeat(64)}"))

        assertThat(result).isEqualTo(JournalCreateUnitResult.Conflict)
        assertThat(journalStore.calls).isZero()
        assertThat(idempotencyStore.saveCalls).isZero()
    }

    @Test
    fun replayOfDeletedJournalFailsInsteadOfReturningIt() {
        val jdbc = RecordingJdbcTemplate(mapOf("revision" to 3L, "deleted_at" to Timestamp.from(Instant.EPOCH)))
        val adapter = adapter(
            RecordingJournalIdGenerator(),
            RecordingJournalStore(),
            RecordingIdempotencyStore(JournalIdempotencyRecord(fingerprint, journalId)),
            jdbc,
        )

        assertThatThrownBy { adapter.create(request(fingerprint)) }
            .isInstanceOfSatisfying(JournalDeletedException::class.java) {
                assertThat(it.journalId).isEqualTo(journalId)
                assertThat(it.revision).isEqualTo(3L)
            }
    }

    @Test
    fun replayOfMissingJournalFailsAsNotFound() {
        val adapter = adapter(
            RecordingJournalIdGenerator(),
            RecordingJournalStore(),
            RecordingIdempotencyStore(JournalIdempotencyRecord(fingerprint, journalId)),
            RecordingJdbcTemplate(null),
        )

        assertThatThrownBy { adapter.create(request(fingerprint)) }.isInstanceOf(JournalNotFoundException::class.java)
    }

    private fun request(fingerprint: String) = JournalCreateUnitRequest(
        owner = owner,
        idempotencyKey = key,
        requestFingerprint = fingerprint,
        command = command,
    )

    private fun adapter(
        generator: JournalIdGenerator,
        journalStore: JournalStore,
        idempotencyStore: JournalIdempotencyRepository,
        jdbc: JdbcTemplate,
    ) = JpaJournalCreateUnitAdapter(
        journalIdGenerator = generator,
        journalStore = journalStore,
        idempotencyStore = idempotencyStore,
        clock = Clock.fixed(Instant.parse("2026-08-12T05:31:00Z"), ZoneOffset.UTC),
        jdbc = jdbc,
    )

    /** 재생 확인이 읽는 저널 행만 흉내 낸다. 조회 인자를 기록한다. */
    private class RecordingJdbcTemplate(private val row: Map<String, Any?>?) : JdbcTemplate() {
        val queries = mutableListOf<List<Any?>>()

        override fun queryForList(sql: String, vararg args: Any?): List<Map<String, Any?>> {
            queries += args.toList()
            return listOfNotNull(row)
        }
    }

    private class RecordingJournalIdGenerator(
        private val id: UUID = UUID.fromString("0190e8f0-8a00-7000-8000-000000000002"),
    ) : JournalIdGenerator {
        var calls = 0

        override fun generate(): UUID {
            calls += 1
            return id
        }
    }

    private class RecordingJournalStore : JournalStore {
        var calls = 0

        override fun save(journalId: UUID, owner: IdentityUserId, command: JournalCreateCommand) {
            calls += 1
        }
    }

    private class RecordingIdempotencyStore(
        private val existing: JournalIdempotencyRecord?,
    ) : JournalIdempotencyRepository {
        var saveCalls = 0
        var savedOwner: IdentityUserId? = null
        var savedKey: String? = null
        var savedOperation: String? = null
        var savedFingerprint: String? = null
        var savedJournalId: UUID? = null

        override fun find(
            owner: IdentityUserId,
            operation: String,
            idempotencyKey: String,
        ): JournalIdempotencyRecord? = existing

        override fun save(
            owner: IdentityUserId,
            operation: String,
            idempotencyKey: String,
            requestFingerprint: String,
            journalId: UUID,
            createdAt: Instant,
        ) {
            saveCalls += 1
            savedOwner = owner
            savedKey = idempotencyKey
            savedOperation = operation
            savedFingerprint = requestFingerprint
            savedJournalId = journalId
        }
    }
}
