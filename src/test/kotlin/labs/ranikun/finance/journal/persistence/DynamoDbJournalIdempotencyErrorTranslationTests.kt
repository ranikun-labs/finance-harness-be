package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.identity.application.IdentityUserId
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.TransientDataAccessResourceException
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputExceededException
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import java.time.Instant
import java.util.UUID

/** Docker 없이 SDK 예외 번역과 메시지 누출 방지를 확인한다. */
class DynamoDbJournalIdempotencyErrorTranslationTests {

    private val secretKey = "contract-secret-key-value"
    private val client: DynamoDbClient = Mockito.mock(DynamoDbClient::class.java)
    private val repository = DynamoDbJournalIdempotencyRepositoryAdapter(
        client,
        JournalIdempotencyDynamoDbProperties(tableName = "finance-idem-unit", region = "us-east-1"),
    )

    private fun save() = repository.save(
        IdentityUserId("111122223333"),
        "journal.create.v1",
        secretKey,
        "v1:sha256:${"f".repeat(64)}",
        UUID.fromString("0190e8f0-8a00-7000-8000-0000000000d1"),
        Instant.parse("2026-08-12T05:30:00Z"),
    )

    @Test
    fun conditionalCheckFailureBecomesNamespaceViolationWithoutKeyOrCause() {
        Mockito.`when`(client.putItem(any(PutItemRequest::class.java)))
            .thenThrow(ConditionalCheckFailedException.builder().message("item $secretKey").build())

        assertThatThrownBy { save() }.isInstanceOfSatisfying(JournalIdempotencyNamespaceViolationException::class.java) { e ->
            assertThat(e.message).doesNotContain(secretKey)
            assertThat(e.cause).isNull()
        }
    }

    @Test
    fun clientFailureIsTranslatedWithoutKeyLeak() {
        Mockito.`when`(client.putItem(any(PutItemRequest::class.java)))
            .thenThrow(SdkClientException.create("connection to $secretKey failed"))

        assertThatThrownBy { save() }.isInstanceOfSatisfying(DataAccessResourceFailureException::class.java) { e ->
            assertThat(e.message).doesNotContain(secretKey)
            assertThat(e.cause).isNull()
        }
    }

    @Test
    fun throttlingIsTransient() {
        Mockito.`when`(client.putItem(any(PutItemRequest::class.java)))
            .thenThrow(ProvisionedThroughputExceededException.builder().message("slow down").build())

        assertThatThrownBy { save() }.isInstanceOf(TransientDataAccessResourceException::class.java)
    }
}
