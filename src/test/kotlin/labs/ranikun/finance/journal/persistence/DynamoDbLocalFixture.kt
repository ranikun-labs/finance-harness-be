package labs.ranikun.finance.journal.persistence

import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.BillingMode
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement
import software.amazon.awssdk.services.dynamodb.model.KeyType
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType
import java.net.URI
import java.util.UUID

/**
 * DynamoDB Local(Testcontainers, amazon/dynamodb-local:2.5.2) 공용 시험 기반.
 * 자격 증명은 DynamoDB Local용 더미 값이며 컨테이너 주소로만 접속한다. 실제 AWS에는 연결하지 않는다.
 * Docker가 없으면 컨테이너 시작에서 실패한다(건너뛰지 않는다).
 */
object DynamoDbLocalFixture {

    private const val IMAGE = "amazon/dynamodb-local:2.5.2"
    private const val PORT = 8000

    private val container by lazy {
        GenericContainer(DockerImageName.parse(IMAGE)).withExposedPorts(PORT).also { it.start() }
    }

    private val endpoint: String by lazy {
        "http://${container.host}:${container.getMappedPort(PORT)}"
    }

    private val client: DynamoDbClient by lazy { localClientBuilder().build() }

    private fun localClientBuilder() = DynamoDbClient.builder()
        .endpointOverride(URI.create(endpoint))
        .region(Region.US_EAST_1)
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))

    /** 전송 과정에 끼어드는 [interceptors]를 붙인 별도 클라이언트. SDK 자동 재시도까지 실제로 돈다. 호출자가 닫는다. */
    fun newClientWith(vararg interceptors: ExecutionInterceptor): DynamoDbClient =
        localClientBuilder().overrideConfiguration { config -> interceptors.forEach { config.addExecutionInterceptor(it) } }.build()

    /** 테스트마다 새 테이블을 만들고 이름을 돌려준다. 같은 테이블로 어댑터와 원시 항목 조회를 함께 쓸 때 쓴다. */
    fun newTableName(): String {
        val tableName = "finance-idem-it-" + UUID.randomUUID().toString().replace("-", "")
        client.createTable(
            CreateTableRequest.builder()
                .tableName(tableName)
                .attributeDefinitions(
                    AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                    AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build(),
                )
                .keySchema(
                    KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                    KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build(),
                )
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .build(),
        )
        return tableName
    }

    /** 생성 단위 시험이 같은 클라이언트로 본문·기록을 쓰고 읽을 때 쓴다. */
    fun clientForTest(): DynamoDbClient = client

    /** 이미 만든 테이블을 가리키는 어댑터. */
    fun repositoryFor(tableName: String): DynamoDbJournalIdempotencyRepositoryAdapter =
        DynamoDbJournalIdempotencyRepositoryAdapter(
            client,
            JournalIdempotencyDynamoDbProperties(tableName = tableName, region = "us-east-1", endpoint = endpoint),
        )

    /** 테스트마다 새 테이블을 만들고, 그 테이블을 가리키는 어댑터를 돌려준다. */
    fun newRepository(): DynamoDbJournalIdempotencyRepositoryAdapter = repositoryFor(newTableName())

    /** 어댑터를 거치지 않고 저장된 원시 항목을 읽는다(속성 값 직접 확인용). 없으면 빈 맵. */
    fun rawItem(tableName: String, pk: String, sk: String): Map<String, AttributeValue> =
        client.getItem(
            GetItemRequest.builder()
                .tableName(tableName)
                .key(mapOf("pk" to AttributeValue.builder().s(pk).build(), "sk" to AttributeValue.builder().s(sk).build()))
                .consistentRead(true)
                .build(),
        ).item()
}
