package labs.ranikun.finance

import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder

/** 필요한 저장소 설정이 빠지면 실제 애플리케이션이 기동하지 않는지 확인한다. 외부 연결 전에 실패하므로 Docker는 필요 없다. */
class StoreSelectionStartupTests {

    private val dynamoDb = listOf(
        "finance.journal.idempotency.store=dynamodb",
        "finance.journal.create-unit.dynamodb.enabled=true",
        "finance.journal.read-store.dynamodb.enabled=true",
        "finance.journal.mutation.dynamodb.enabled=true",
        "finance.journal.retrospective.dynamodb.enabled=true",
        "finance.journal.idempotency.dynamodb.region=us-east-1",
    )

    @Test
    fun defaultModeStillRequiresPostgres() {
        // FINANCE_DB_URL이 없어 데이터소스를 만들지 못한다. PostgreSQL 없이 조용히 기동되면 안 된다.
        assertThatThrownBy { start(emptyList()) }
            .hasStackTraceContaining("Error creating bean with name 'dataSource'")
            .hasStackTraceContaining("'url' must start with")
    }

    @Test
    fun dynamoDbModeRequiresTheTableName() {
        assertThatThrownBy { start(dynamoDb) }.hasStackTraceContaining("finance.journal.idempotency.dynamodb.table-name")
    }

    @Test
    fun storeAloneIsRejectedInsteadOfStartingWithoutPostgres() {
        assertThatThrownBy { start(dynamoDb.take(1)) }.hasStackTraceContaining("저널 DynamoDB 스위치는 모두 함께 켜거나 모두 꺼야 한다")
    }

    @Test
    fun switchesWithoutTheStoreAreRejectedBeforeConnectingToPostgres() {
        assertThatThrownBy { start(dynamoDb.drop(1)) }.hasStackTraceContaining("저널 DynamoDB 스위치는 모두 함께 켜거나 모두 꺼야 한다")
    }

    private fun start(properties: List<String>) {
        SpringApplicationBuilder(FinanceHarnessBeApplication::class.java)
            .profiles("test")
            .properties("server.port=0")
            .run(*properties.map { "--$it" }.toTypedArray())
            .close()
    }
}
