package labs.ranikun.finance.journal.persistence

import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/**
 * SDK가 스로틀 응답을 스스로 다시 보내는지 실제 전송 횟수로 확인한다. 앱의 재시도([DynamoDbThrottleRetry])가 이 사실에 기댄다.
 * 응답은 고정된 오류를 돌려주는 로컬 HTTP 서버가 만든다. DynamoDB Local은 스로틀을 재현하지 않는다.
 */
class DynamoDbSdkRetryTests {

    private val sent = CopyOnWriteArrayList<String>()
    private var error = ""
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            sent += exchange.requestBody.readBytes().decodeToString()
            val body = error.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/x-amz-json-1.0")
            exchange.sendResponseHeaders(400, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }

    /** 앱 설정과 같이 재시도 정책을 따로 정하지 않는다. */
    private val client: DynamoDbClient = DynamoDbClient.builder()
        .region(Region.US_EAST_1)
        .endpointOverride(URI.create("http://127.0.0.1:${server.address.port}"))
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
        .build()

    @AfterEach
    fun close() {
        client.close()
        server.stop(0)
    }

    @Test
    fun cancelledTransactionIsSentOnlyOnceEvenWhenTheReasonIsThrottling() {
        error = """{"__type":"com.amazonaws.dynamodb.v20120810#TransactionCanceledException","Message":"cancelled",
            "CancellationReasons":[{"Code":"ThrottlingError","Message":"m"},{"Code":"None"}]}"""

        assertThatThrownBy { client.transactWriteItems(TransactWriteItemsRequest.builder().build()) }
            .isInstanceOfSatisfying(TransactionCanceledException::class.java) {
                assertThat(it.cancellationReasons().first().code()).isEqualTo("ThrottlingError")
            }

        assertThat(sent).hasSize(1)
    }

    @Test
    fun throttledCallIsResentByTheSdkWithTheSameToken() {
        error = """{"__type":"com.amazon.coral.availability#ThrottlingException","message":"slow down"}"""

        assertThatThrownBy { client.transactWriteItems(TransactWriteItemsRequest.builder().build()) }
            .isInstanceOf(DynamoDbException::class.java)

        assertThat(sent.size).isGreaterThan(1)
        assertThat(sent.toSet()).hasSize(1)
    }
}
