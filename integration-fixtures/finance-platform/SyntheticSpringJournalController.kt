package labs.ranikun.finance.generalanalysis.adapter

import labs.ranikun.finance.journal.application.JournalNotFoundException
import labs.ranikun.finance.journal.application.JournalReviewApplicationService
import labs.ranikun.finance.journal.application.JournalReviewRevisionConflictException
import labs.ranikun.finance.journal.application.JournalReviewUnavailableException
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** Test-classpath-only, explicitly opted-in; never registered in production. */
@RestController
@Profile("test & synthetic-journal-spring & !prod & !production")
@ConditionalOnProperty(prefix = "finance.synthetic-journal-review", name = ["enabled"], havingValue = "true")
class SyntheticSpringJournalController(private val reviewService: JournalReviewApplicationService) {
    @PostMapping("/finance/journals/{journalId}/synthetic-ai-review")
    fun review(@PathVariable journalId: UUID, @RequestHeader("X-Synthetic-Journal-Revision") revision: Long): ResponseEntity<Any> = try {
        ResponseEntity.ok().header("Cache-Control", "no-store").body(reviewService.review(journalId, revision))
    } catch (_: JournalNotFoundException) {
        ResponseEntity.status(HttpStatus.NOT_FOUND).build()
    } catch (_: JournalReviewRevisionConflictException) {
        ResponseEntity.status(HttpStatus.CONFLICT).build()
    } catch (_: JournalReviewUnavailableException) {
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build()
    }
}
