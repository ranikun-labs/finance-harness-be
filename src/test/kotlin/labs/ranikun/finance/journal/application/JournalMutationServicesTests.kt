package labs.ranikun.finance.journal.application

import labs.ranikun.finance.identity.application.CurrentUserPort
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.domain.JournalAction
import labs.ranikun.finance.journal.persistence.InMemoryJournalDeletedListPort
import labs.ranikun.finance.journal.persistence.InMemoryJournalMutationUnitPort
import labs.ranikun.finance.journal.persistence.StoredJournal
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** 수정·삭제·복구 서비스가 포트 분리 전과 같은 오류 우선순위(404 → 400 → 409 → 400)와 결과를 내는지 확인한다. */
class JournalMutationServicesTests {

    private val owner = IdentityUserId("owner-a")
    private val studyId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e1")
    private val investmentId = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000e2")
    private val study = JournalEditContent.Study("title", "content", listOf("question"))
    private val investment = JournalEditContent.Investment("Asset", JournalAction.BUY, "reasoning", null)
    private val port = InMemoryJournalMutationUnitPort()
    private val deletedJournals = InMemoryJournalDeletedListPort()
    private val currentUser = object : CurrentUserPort {
        override fun currentUserId(): IdentityUserId = owner
    }
    private val updates = JournalUpdateService(currentUser, port)
    private val lifecycle = JournalLifecycleService(currentUser, port, deletedJournals)

    @BeforeEach
    fun seed() {
        port.seed(owner, studyId, StoredJournal(3, false, study))
        port.seed(owner, investmentId, StoredJournal(0, false, investment))
    }

    @Test
    fun updateReportsMissingJournalBeforeMalformedRequest() {
        assertThatThrownBy { updates.update(UUID.randomUUID(), mapOf("unknown" to 1)) }
            .isInstanceOf(JournalNotFoundException::class.java)
    }

    @Test
    fun updateReportsMalformedRevisionBeforeConflictAndConflictBeforeInvalidFields() {
        assertInvalid("request") { updates.update(studyId, mapOf("expectedRevision" to 3)) }
        for (revision in listOf(null, "3", 3.0, -1, JOURNAL_MAX_REVISION + 1)) {
            assertInvalid("expectedRevision") { updates.update(studyId, edit(revision, "not-a-map")) }
        }
        assertThatThrownBy { updates.update(studyId, edit(2, "not-a-map")) }
            .isInstanceOf(JournalRevisionConflictException::class.java)
        assertInvalid("fields") { updates.update(studyId, edit(3, "not-a-map")) }
        assertThat(port.stored(studyId)).isEqualTo(StoredJournal(3, false, study))
    }

    @Test
    fun updateValidatesFieldsByStoredType() {
        assertInvalid("fields") { updates.update(studyId, edit(3, mapOf("assetName" to "Asset"))) }
        assertInvalid("title") {
            updates.update(studyId, edit(3, mapOf("title" to " ", "keyContent" to "c", "openQuestions" to emptyList<String>())))
        }
        assertInvalid("openQuestions") {
            updates.update(studyId, edit(3, mapOf("title" to "t", "keyContent" to "c", "openQuestions" to List(11) { "q" })))
        }
        assertInvalid("action/emotion") {
            updates.update(investmentId, edit(0, mapOf("assetName" to "A", "action" to "hold", "reasoning" to "r")))
        }
        assertThat(port.stored(studyId)).isEqualTo(StoredJournal(3, false, study))
        assertThat(port.stored(investmentId)).isEqualTo(StoredJournal(0, false, investment))
    }

    @Test
    fun updateStoresTrimmedContentAndReturnsTheNewRevision() {
        val fields = mapOf("title" to " new ", "keyContent" to " body ", "openQuestions" to listOf(" b ", "a"))

        assertThat(updates.update(studyId, edit(3, fields))).isEqualTo(4)

        assertThat(port.stored(studyId))
            .isEqualTo(StoredJournal(4, false, JournalEditContent.Study("new", "body", listOf("b", "a"))))
    }

    @Test
    fun transitionReportsMalformedRequestBeforeMissingJournal() {
        assertInvalid("request") { lifecycle.transition(UUID.randomUUID(), emptyMap(), restore = false) }
        assertInvalid("expectedRevision") { lifecycle.transition(UUID.randomUUID(), revision("0"), restore = false) }
        assertThatThrownBy { lifecycle.transition(UUID.randomUUID(), revision(0), restore = false) }
            .isInstanceOf(JournalNotFoundException::class.java)
    }

    @Test
    fun transitionReturnsTheSameStateForAppliedAndRepeatedCalls() {
        val deleted = JournalLifecycleState(studyId.toString(), 4, "deleted")
        val active = JournalLifecycleState(studyId.toString(), 5, "active")

        repeat(2) { assertThat(lifecycle.transition(studyId, revision(3), restore = false)).isEqualTo(deleted) }
        repeat(2) { assertThat(lifecycle.transition(studyId, revision(4), restore = true)).isEqualTo(active) }
        assertThatThrownBy { lifecycle.transition(studyId, revision(3), restore = false) }
            .isInstanceOf(JournalRevisionConflictException::class.java)
    }

    @Test
    fun deletedListShowsOnlyLifecycleFieldsOfTheCurrentUser() {
        val deletedAt = Instant.parse("2026-08-12T05:30:00.123456Z")
        deletedJournals.put(owner, JournalDeletedRecord(studyId, "study", 4, deletedAt))
        deletedJournals.put(IdentityUserId("owner-b"), JournalDeletedRecord(investmentId, "investment", 1, deletedAt))

        assertThat(lifecycle.deletedList()).isEqualTo(
            mapOf(
                "items" to listOf(
                    mapOf(
                        "journalId" to studyId.toString(),
                        "type" to "study",
                        "revision" to 4L,
                        "deletedAt" to "2026-08-12T05:30:00.123456Z",
                    ),
                ),
                "hasMore" to false,
            ),
        )
    }

    @Test
    fun deletedListShowsTheLatestHundredAndTellsWhetherMoreExist() {
        val first = Instant.parse("2026-08-12T05:30:00Z")
        val ids = (0L..100L).map { UUID(0x0190e8f08a007000, Long.MIN_VALUE + it) }
        ids.take(100).forEachIndexed { index, id ->
            deletedJournals.put(owner, JournalDeletedRecord(id, "study", 1, first.plusSeconds(index.toLong())))
        }
        assertThat(lifecycle.deletedList()["hasMore"]).isEqualTo(false)
        assertThat(lifecycle.deletedList()["items"] as List<*>).hasSize(100)

        deletedJournals.put(owner, JournalDeletedRecord(ids.last(), "study", 1, first.plusSeconds(100)))

        val page = lifecycle.deletedList()
        assertThat(page["hasMore"]).isEqualTo(true)
        assertThat((page["items"] as List<*>).map { (it as Map<*, *>)["journalId"] })
            .isEqualTo(ids.drop(1).reversed().map(UUID::toString))
    }

    private fun edit(revision: Any?, fields: Any?) = mapOf("expectedRevision" to revision, "fields" to fields)

    private fun revision(value: Any?) = mapOf("expectedRevision" to value)

    private fun assertInvalid(field: String, action: () -> Unit) {
        assertThatThrownBy { action() }
            .isInstanceOfSatisfying(InvalidJournalEditException::class.java) { assertThat(it.field).isEqualTo(field) }
    }
}
