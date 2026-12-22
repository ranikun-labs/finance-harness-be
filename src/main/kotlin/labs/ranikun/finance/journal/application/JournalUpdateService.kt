package labs.ranikun.finance.journal.application

import labs.ranikun.finance.identity.application.CurrentUserPort
import labs.ranikun.finance.journal.domain.JournalAction
import labs.ranikun.finance.journal.domain.JournalEmotion
import labs.ranikun.finance.journal.domain.JournalType
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

class InvalidJournalEditException(val field: String) : IllegalArgumentException("Invalid Journal edit")

class JournalRevisionConflictException : IllegalStateException("Journal revision conflict")

/** Explicit user correction only. Does not mutate time, owner, creation replay, context or retrospective. */
@Service
class JournalUpdateService(private val currentUserPort: CurrentUserPort, private val mutations: JournalMutationUnitPort) {
    @Transactional
    fun update(id: UUID, request: Map<String, Any?>): Long {
        val owner = currentUserPort.currentUserId()
        return when (val result = mutations.edit(JournalEditUnitRequest(owner, id, RequestedChange(request)))) {
            is JournalEditUnitResult.Applied -> result.revision
            JournalEditUnitResult.RevisionConflict -> throw JournalRevisionConflictException()
            JournalEditUnitResult.NotFound -> throw JournalNotFoundException()
        }
    }

    /** 요청 검증. 저널이 없으면 404, 리비전이 다르면 409가 본문 검증(400)보다 먼저이도록 포트가 정한 순서로 호출된다. */
    private class RequestedChange(private val request: Map<String, Any?>) : JournalEditChange {
        override fun expectedRevision(): Long {
            if (request.keys != setOf("expectedRevision", "fields")) invalid("request")
            val number = request["expectedRevision"]
            if (number !is Int && number !is Long) invalid("expectedRevision")
            val expected = (number as Number).toLong()
            if (expected < 0 || expected > JOURNAL_MAX_REVISION) invalid("expectedRevision")
            return expected
        }

        override fun contentFor(type: JournalType): JournalEditContent {
            val fields = request["fields"] as? Map<*, *> ?: invalid("fields")
            return when (type) {
                JournalType.INVESTMENT -> investment(fields)
                JournalType.STUDY -> study(fields)
            }
        }

        private fun investment(fields: Map<*, *>): JournalEditContent.Investment {
            if (fields.keys.any { it !in setOf("assetName", "action", "reasoning", "emotion") }) invalid("fields")
            val asset = text(fields["assetName"], "assetName", 120)
            val action = text(fields["action"], "action", 16)
            val reasoning = text(fields["reasoning"], "reasoning", 4000)
            val emotion = fields["emotion"]?.let { text(it, "emotion", 16) }
            return try {
                JournalEditContent.Investment(asset, JournalAction.fromWire(action), reasoning, emotion?.let(JournalEmotion::fromWire))
            } catch (_: IllegalArgumentException) { invalid("action/emotion") }
        }

        private fun study(fields: Map<*, *>): JournalEditContent.Study {
            if (fields.keys != setOf("title", "keyContent", "openQuestions")) invalid("fields")
            val title = text(fields["title"], "title", 120)
            val content = text(fields["keyContent"], "keyContent", 6000)
            val questions = fields["openQuestions"] as? List<*> ?: invalid("openQuestions")
            if (questions.size > 10) invalid("openQuestions")
            return JournalEditContent.Study(title, content, questions.map { text(it, "openQuestions", 500) })
        }

        private fun text(value: Any?, field: String, max: Int): String {
            val raw = value as? String ?: invalid(field)
            if (raw.isBlank() || raw.length > max) invalid(field)
            return raw.trim()
        }

        private fun invalid(field: String): Nothing = throw InvalidJournalEditException(field)
    }
}
