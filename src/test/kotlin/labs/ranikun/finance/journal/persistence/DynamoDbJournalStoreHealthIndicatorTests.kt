package labs.ranikun.finance.journal.persistence

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import org.springframework.boot.health.contributor.Status
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException

class DynamoDbJournalStoreHealthIndicatorTests {

    private val client: DynamoDbClient = Mockito.mock(DynamoDbClient::class.java)
    private val indicator = DynamoDbJournalStoreHealthIndicator(client, "health-table")

    @Test
    fun staysDownUntilTheTableAnswersOnceAndThenStopsReading() {
        Mockito.`when`(client.getItem(any(GetItemRequest::class.java)))
            .thenThrow(ResourceNotFoundException.builder().message("health-table in account 000").build())
            .thenReturn(GetItemResponse.builder().build())

        val down = indicator.health()!!
        assertThat(down.status).isEqualTo(Status.DOWN)
        assertThat(down.details).isEqualTo(mapOf("error" to "ResourceNotFoundException"))

        repeat(5) { assertThat(indicator.health()!!.status).isEqualTo(Status.UP) }

        val sent = ArgumentCaptor.forClass(GetItemRequest::class.java)
        Mockito.verify(client, Mockito.times(2)).getItem(sent.capture())
        assertThat(sent.allValues).allMatch { it.tableName() == "health-table" && it.overrideConfiguration().get().apiCallTimeout().isPresent }
    }
}
