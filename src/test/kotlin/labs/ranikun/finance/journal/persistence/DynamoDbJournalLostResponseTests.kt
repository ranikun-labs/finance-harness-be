package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalCreateCommand
import labs.ranikun.finance.journal.application.JournalCreateUnitRequest
import labs.ranikun.finance.journal.application.JournalCreateUnitResult
import labs.ranikun.finance.journal.application.JournalEditChange
import labs.ranikun.finance.journal.application.JournalEditContent
import labs.ranikun.finance.journal.application.JournalEditUnitRequest
import labs.ranikun.finance.journal.application.JournalEditUnitResult
import labs.ranikun.finance.journal.application.JournalIdGenerator
import labs.ranikun.finance.journal.application.JournalLifecycleTarget
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendRequest
import labs.ranikun.finance.journal.application.JournalRetrospectiveAppendResult
import labs.ranikun.finance.journal.application.JournalTransitionUnitRequest
import labs.ranikun.finance.journal.application.JournalTransitionUnitResult
import labs.ranikun.finance.journal.application.ResolvedJournalTime
import labs.ranikun.finance.journal.application.RetrospectiveContent
import labs.ranikun.finance.journal.domain.JournalIdempotencyRecord
import labs.ranikun.finance.journal.domain.JournalType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import software.amazon.awssdk.core.exception.RetryableException
import software.amazon.awssdk.core.interceptor.Context
import software.amazon.awssdk.core.interceptor.ExecutionAttributes
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID

/**
 * "저장은 됐지만 응답이 유실"된 쓰기를 SDK가 자동으로 다시 보낼 때, 모든 저널 쓰기가 자기 결과를 남의 변경으로 오해하지 않는지 확인한다.
 * 응답은 DynamoDB Local이 처리한 뒤에 버리고, 재전송은 실제 SDK 재시도가 한다.
 */
class DynamoDbJournalLostResponseTests {

    private val responses = DropFirstWriteResponse()
    private val client = DynamoDbLocalFixture.newClientWith(responses)
    private val tableName = DynamoDbLocalFixture.newTableName()
    private val properties = JournalIdempotencyDynamoDbProperties(tableName = tableName, region = "us-east-1")
    private val owner = IdentityUserId("lost-user")
    private val id = UUID.fromString("0190e8f0-8a00-7000-8000-0000000000f7")
    private val fingerprint = "v1:sha256:" + "a".repeat(64)
    private val creates = DynamoDbJournalCreateUnitAdapter(
        client,
        properties,
        object : JournalIdGenerator {
            override fun generate(): UUID = id
        },
        Clock.systemUTC(),
    )
    private val mutations = DynamoDbJournalMutationUnitAdapter(client, properties, Clock.systemUTC())
    private val retrospectives = DynamoDbJournalRetrospectiveAdapter(client, properties, Clock.systemUTC())

    @AfterEach
    fun closeClient() = client.close()

    @Test
    fun everyJournalWriteReportsItsOwnResult() {
        assertThat(losingResponse { create() }).isEqualTo(JournalCreateUnitResult.Created(id))

        val appended = losingResponse { append() }
        assertThat(appended).isInstanceOf(JournalRetrospectiveAppendResult.Appended::class.java)
        assertThat(retrospectives.list(owner, id, 10))
            .containsExactly((appended as JournalRetrospectiveAppendResult.Appended).retrospective)

        assertThat(losingResponse { edit() }).isEqualTo(JournalEditUnitResult.Applied(1))
        assertThat(losingResponse { transition(1, JournalLifecycleTarget.DELETED) }).isEqualTo(JournalTransitionUnitResult.Applied(2))
        assertThat(losingResponse { transition(2, JournalLifecycleTarget.ACTIVE) }).isEqualTo(JournalTransitionUnitResult.Applied(3))

        val body = DynamoDbLocalFixture.rawItem(tableName, "USER#lost-user", "JOURNAL#" + id)
        assertThat(body.getValue("revision").n()).isEqualTo("3")
    }

    @Test
    fun standaloneIdempotencyRecordRecognizesItsOwnWrite() {
        val records = DynamoDbJournalIdempotencyRepositoryAdapter(client, properties)

        losingResponse { records.save(owner, "op", "key", fingerprint, id, Instant.now()) }

        assertThat(records.find(owner, "op", "key")).isEqualTo(JournalIdempotencyRecord(fingerprint, id))
    }

    /** 다음 쓰기의 첫 응답을 버린다. 실제로 두 번 전송됐는지도 확인해, 재전송 없이 통과하는 경우를 막는다. */
    private fun <T> losingResponse(write: () -> T): T {
        responses.sent.clear()
        val result = write()
        assertThat(responses.sent).hasSize(2)
        return result
    }

    private fun create() = creates.create(
        JournalCreateUnitRequest(
            owner,
            "create",
            fingerprint,
            JournalCreateCommand.Study(
                "t", "k", emptyList(),
                ResolvedJournalTime(Instant.parse("2026-08-12T05:30:00Z"), LocalDateTime.of(2026, 8, 12, 14, 30), "Asia/Seoul"),
            ),
        ),
    )

    private fun append() = retrospectives.append(
        JournalRetrospectiveAppendRequest(owner, id, UUID.randomUUID(), "k", RetrospectiveContent(0, "회고", null, null, null)),
    )

    private fun edit() = mutations.edit(
        JournalEditUnitRequest(
            owner,
            id,
            object : JournalEditChange {
                override fun expectedRevision(): Long = 0
                override fun contentFor(type: JournalType): JournalEditContent = JournalEditContent.Study("edited", "k", emptyList())
            },
        ),
    )

    private fun transition(expected: Long, target: JournalLifecycleTarget) =
        mutations.transition(JournalTransitionUnitRequest(owner, id, expected, target))

    /** 쓰기 요청의 첫 전송 응답만 버린다. 이 시점에는 서버가 이미 처리를 마쳤다. */
    private class DropFirstWriteResponse : ExecutionInterceptor {
        val sent = ArrayList<Any>()

        override fun afterTransmission(context: Context.AfterTransmission, executionAttributes: ExecutionAttributes) {
            val request = context.request()
            if (request !is TransactWriteItemsRequest && request !is PutItemRequest) return
            sent.add(request)
            if (sent.size == 1) throw RetryableException.create("response lost")
        }
    }
}
