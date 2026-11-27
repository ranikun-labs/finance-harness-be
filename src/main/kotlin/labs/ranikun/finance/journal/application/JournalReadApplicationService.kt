package labs.ranikun.finance.journal.application

import labs.ranikun.finance.identity.application.CurrentUserPort
import labs.ranikun.finance.identity.application.IdentityUserId
import org.springframework.stereotype.Service
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID

interface JournalReadStore {

    fun findDetail(owner: IdentityUserId, journalId: UUID): JournalDetailRecord?

    fun findStudyOpenQuestions(owner: IdentityUserId, journalId: UUID): List<String>

    fun findList(owner: IdentityUserId, cursor: JournalCursor?, limitPlusOne: Int, type: String? = null): List<JournalListRecord>
}

data class JournalDetailRecord(
    val journalId: UUID,
    val type: String,
    val occurredLocalAt: LocalDateTime,
    val timeZone: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val assetName: String?,
    val action: String?,
    val reasoning: String?,
    val emotion: String?,
    val title: String?,
    val keyContent: String?,
    val revision: Long = 0,
    val openQuestions: List<String> = emptyList(),
)

data class JournalCursor(
    val version: Int,
    val occurredAtUtc: Instant,
    val journalId: UUID,
    val type: String? = null,
)

data class JournalListRecord(
    val journalId: UUID,
    val type: String,
    val occurredAtUtc: Instant,
    val occurredLocalAt: LocalDateTime,
    val timeZone: String,
    val assetName: String?,
    val action: String?,
    val title: String?,
)

data class JournalListPage(
    val items: List<JournalListRecord>,
    val nextCursor: JournalCursor?,
)

sealed interface JournalDetail {

    val journalId: UUID
    val occurredLocalAt: LocalDateTime
    val timeZone: String
    val createdAt: Instant
    val updatedAt: Instant
    val revision: Long

    data class Investment(
        override val journalId: UUID,
        override val occurredLocalAt: LocalDateTime,
        override val timeZone: String,
        override val createdAt: Instant,
        override val updatedAt: Instant,
        val assetName: String,
        val action: String,
        val reasoning: String,
        val emotion: String?,
        override val revision: Long = 0,
    ) : JournalDetail

    data class Study(
        override val journalId: UUID,
        override val occurredLocalAt: LocalDateTime,
        override val timeZone: String,
        override val createdAt: Instant,
        override val updatedAt: Instant,
        val title: String,
        val keyContent: String,
        val openQuestions: List<String>,
        override val revision: Long = 0,
    ) : JournalDetail
}

class JournalNotFoundException : NoSuchElementException("Journal not found.")

@Service
class JournalReadApplicationService(
    private val currentUserPort: CurrentUserPort,
    private val journalReadStore: JournalReadStore,
) {

    fun findDetail(journalId: UUID): JournalDetail {
        val owner = currentUserPort.currentUserId()
        return findDetailForOwner(owner, journalId)
    }

    /** Internal use-case seam for callers that already resolved the trusted current user once. */
    internal fun findDetailForOwner(owner: IdentityUserId, journalId: UUID): JournalDetail {
        val record = journalReadStore.findDetail(owner, journalId) ?: throw JournalNotFoundException()

        return when (record.type) {
            "investment" -> JournalDetail.Investment(
                journalId = record.journalId,
                revision = record.revision,
                occurredLocalAt = record.occurredLocalAt,
                timeZone = record.timeZone,
                createdAt = record.createdAt,
                updatedAt = record.updatedAt,
                assetName = requireNotNull(record.assetName),
                action = requireNotNull(record.action),
                reasoning = requireNotNull(record.reasoning),
                emotion = record.emotion,
            )

            "study" -> JournalDetail.Study(
                journalId = record.journalId,
                revision = record.revision,
                occurredLocalAt = record.occurredLocalAt,
                timeZone = record.timeZone,
                createdAt = record.createdAt,
                updatedAt = record.updatedAt,
                title = requireNotNull(record.title),
                keyContent = requireNotNull(record.keyContent),
                openQuestions = record.openQuestions,
            )

            else -> error("Unknown persisted Journal type: ${record.type}")
        }
    }

    fun findList(limit: Int, cursor: JournalCursor?, type: String? = null): JournalListPage {
        val owner = currentUserPort.currentUserId()
        val rows = journalReadStore.findList(owner, cursor, limit + 1, type)
        val hasNextPage = rows.size > limit
        val items = if (hasNextPage) rows.take(limit) else rows
        val nextCursor = if (hasNextPage) {
            items.last().let { last ->
                JournalCursor(
                    version = if (type == null) CURSOR_VERSION else 2,
                    type = type,
                    occurredAtUtc = last.occurredAtUtc,
                    journalId = last.journalId,
                )
            }
        } else {
            null
        }
        return JournalListPage(items, nextCursor)
    }

    private companion object {
        const val CURSOR_VERSION = 1
    }
}
