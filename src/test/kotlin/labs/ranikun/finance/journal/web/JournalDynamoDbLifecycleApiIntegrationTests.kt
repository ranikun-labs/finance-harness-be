package labs.ranikun.finance.journal.web

import io.micrometer.core.instrument.MeterRegistry
import labs.ranikun.finance.identity.application.CurrentUserPort
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.persistence.DynamoDbLocalFixture
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.transaction.TransactionManager
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import javax.sql.DataSource
import jakarta.persistence.EntityManagerFactory

/**
 * PostgreSQL 없이 저널 DynamoDB 스위치를 모두 켜고 HTTP로 생성·수정·삭제·삭제 목록·복구·회고를 돌린다(DynamoDB Local).
 * 상태 코드와 응답 모양이 PostgreSQL일 때([labs.ranikun.finance.journal.JournalLifecycleIntegrationTests])와 같고,
 * 사용자 확인은 시험용 포트로 바꾼다. DynamoDB 저장소는 local·test 외의 프로필이 섞이면 기동을 거부하기 때문이다.
 * PostgreSQL 컨테이너도 접속 설정도 주지 않는다. 기동이 되고 관련 빈이 하나도 없는지 확인한다.
 */
@AutoConfigureMockMvc
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "finance.journal.idempotency.store=dynamodb",
        "finance.journal.create-unit.dynamodb.enabled=true",
        "finance.journal.read-store.dynamodb.enabled=true",
        "finance.journal.mutation.dynamodb.enabled=true",
        "finance.journal.retrospective.dynamodb.enabled=true",
        "finance.journal.retrospectives.enabled=true",
        "finance.journal.idempotency.dynamodb.region=us-east-1",
        "finance.journal.idempotency.dynamodb.endpoint=http://127.0.0.1:1",
    ],
)
@Import(JournalDynamoDbLifecycleApiIntegrationTests.LocalClientConfiguration::class)
@ActiveProfiles("test")
class JournalDynamoDbLifecycleApiIntegrationTests {

    @Autowired
    lateinit var mvc: MockMvc

    @Autowired
    lateinit var context: ApplicationContext

    @Autowired
    lateinit var currentUser: SwitchableUser

    private val mapper = JsonMapper.builder().build()

    @Test
    fun startsReadyWithoutAnyPostgresBean() {
        val postgresTypes = listOf(
            DataSource::class.java, JdbcOperations::class.java, EntityManagerFactory::class.java,
            Flyway::class.java, TransactionManager::class.java,
        )
        assertThat(postgresTypes).allMatch { context.getBeanNamesForType(it).isEmpty() }
        assertThat(context.beanDefinitionNames).noneMatch { name ->
            listOf("jdbcJournal", "jpaJournal", "jdbcStatementDuration", "JpaRepository").any { it in name }
        }

        // 준비 상태는 실제 테이블을 한 번 읽어 확인한 결과다.
        for (path in listOf("health", "health/readiness", "health/liveness")) {
            val url = "http://127.0.0.1:${context.environment.getRequiredProperty("local.management.port")}/actuator/$path"
            val response = HttpClient.newHttpClient()
                .send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString())
            assertThat(response.statusCode()).describedAs(path).isEqualTo(200)
            assertThat(response.body()).contains("\"status\":\"UP\"")
        }
        assertThat(context.containsBean("dbHealthIndicator")).isTrue()
    }

    @Test
    fun editDeleteListAndRestoreKeepTheApiContract() {
        val created = send(create())
        assertThat(created.status).isEqualTo(201)
        val id = json(created).get("journalId").asString()

        assertThat(send(edit(id, 0)).status).isEqualTo(200)
        assertThat(send(edit(id, 0)).status).isEqualTo(409)
        assertThat(json(send(get("/finance/journals/$id"))).get("title").asString()).isEqualTo("edited")

        repeat(2) {
            val deleted = send(transition(id, "delete", 1))
            assertThat(deleted.status).isEqualTo(200)
            assertThat(json(deleted)).isEqualTo(mapper.readTree("""{"journalId":"$id","revision":2,"state":"deleted"}"""))
        }
        assertThat(send(get("/finance/journals/$id")).status).isEqualTo(404)
        assertThat(send(edit(id, 2)).status).isEqualTo(404)
        assertThat(json(send(get("/finance/journals"))).get("items").size()).isZero()
        assertThat(send(create()).status).isEqualTo(410)

        val deletedList = json(send(get("/finance/journals/deleted")))
        assertThat(deletedList.get("hasMore").asBoolean()).isFalse()
        val item = deletedList.get("items").single()
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("journalId", "type", "revision", "deletedAt")
        assertThat(item.get("journalId").asString()).isEqualTo(id)
        assertThat(item.get("revision").asLong()).isEqualTo(2)

        // 남의 저널은 없는 저널과 같은 응답이고 삭제 목록에도 보이지 않는다.
        assertThat(send(transition(id, "restore", 2), "owner-b").status).isEqualTo(404)
        assertThat(json(send(get("/finance/journals/deleted"), "owner-b")).get("items").size()).isZero()

        repeat(2) { assertThat(send(transition(id, "restore", 2)).status).isEqualTo(200) }
        assertThat(send(transition(id, "delete", 1)).status).isEqualTo(409)
        assertThat(json(send(get("/finance/journals/$id"))).get("revision").asLong()).isEqualTo(3)
        assertThat(json(send(get("/finance/journals"))).get("items").single().get("journalId").asString()).isEqualTo(id)
        assertThat(json(send(get("/finance/journals/deleted"))).get("items").size()).isZero()
        assertThat(json(send(create())).get("journalId").asString()).isEqualTo(id)
    }

    @Test
    fun retrospectivesKeepTheApiContract() {
        val owner = "owner-retro"
        val id = json(send(create("dynamo-retro"), owner)).get("journalId").asString()
        val path = "/finance/journals/$id/retrospectives"
        assertThat(json(send(get(path), owner))).isEqualTo(mapper.readTree("""{"items":[],"hasMore":false}"""))

        val created = send(append(path, "r-1", 0), owner)
        assertThat(created.status).isEqualTo(201)
        val first = json(created)
        assertThat(first.propertyNames()).containsExactlyInAnyOrder(
            "retrospectiveId", "journalId", "sourceRevision", "createdAt", "body", "outcomeObservation", "decisionQuality", "nextCheck",
        )
        assertThat(first.get("outcomeObservation").isNull).isTrue()
        assertThat(json(send(get(created.getHeader("Location")!!), owner))).isEqualTo(first)

        // 저널이 바뀐 뒤에도 같은 요청은 처음 회고를 돌려주고, 같은 키의 다른 내용과 오래된 리비전은 서로 다른 409다.
        assertThat(send(edit(id, 0), owner).status).isEqualTo(200)
        val replayed = send(append(path, "r-1", 0), owner)
        assertThat(replayed.status).isEqualTo(201)
        assertThat(json(replayed)).isEqualTo(first)
        assertProblem(send(append(path, "r-1", 0, "다른 내용"), owner), 409, "idempotency_key_reused")
        assertProblem(send(append(path, "r-2", 0), owner), 409, "journal_revision_conflict")

        repeat(50) { assertThat(send(append(path, "more-$it", 1), owner).status).isEqualTo(201) }
        val page = json(send(get(path), owner))
        assertThat(page.get("items").size()).isEqualTo(50)
        assertThat(page.get("hasMore").asBoolean()).isTrue()

        assertThat(send(get(path), "owner-b").status).isEqualTo(404)
        assertThat(send(append(path, "r-1", 0), "owner-b").status).isEqualTo(404)

        assertThat(send(transition(id, "delete", 1), owner).status).isEqualTo(200)
        assertThat(send(get(path), owner).status).isEqualTo(404)
        assertThat(send(get("$path/${first.get("retrospectiveId").asString()}"), owner).status).isEqualTo(404)
        assertThat(send(append(path, "r-1", 0), owner).status).isEqualTo(404)
        assertThat(send(transition(id, "restore", 2), owner).status).isEqualTo(200)
        assertThat(json(send(get(path), owner))).isEqualTo(page)
    }

    /** 투자 저널과 목록의 커서·유형 필터·크기 검증도 PostgreSQL 없이 같은 계약으로 돈다. */
    @Test
    fun investmentsPagingAndTypeFilterKeepTheApiContract() {
        val owner = "owner-list"
        val investments = (0..4).map { json(send(createInvestment("buy-$it", it), owner)).get("journalId").asString() }
        val study = json(send(create("study"), owner)).get("journalId").asString()

        val detail = json(send(get("/finance/journals/${investments[0]}"), owner))
        assertThat(detail.get("type").asString()).isEqualTo("investment")
        assertThat(detail.get("assetName").asString()).isEqualTo("asset-0")
        val changed = patch("/finance/journals/${investments[0]}").contentType(MediaType.APPLICATION_JSON).content(
            """{"expectedRevision":0,"fields":{"assetName":"edited","action":"sell","reasoning":"r2","emotion":null}}""",
        )
        assertThat(send(changed, owner).status).isEqualTo(200)
        assertThat(json(send(get("/finance/journals/${investments[0]}"), owner)).get("assetName").asString()).isEqualTo("edited")

        assertThat(walk("/finance/journals?limit=2", owner)).isEqualTo(investments.reversed() + study)
        assertThat(walk("/finance/journals?limit=2&type=investment", owner)).isEqualTo(investments.reversed())
        assertThat(walk("/finance/journals?limit=2&type=study", owner)).containsExactly(study)

        assertProblem(send(createInvestment("buy-0", 9), owner), 409, "idempotency_key_reused")
        assertThat(send(get("/finance/journals?limit=101"), owner).status).isEqualTo(400)
        assertThat(send(get("/finance/journals?type=other"), owner).status).isEqualTo(400)
    }

    /** 커서가 끝날 때까지 넘기며 저널 ID를 모은다. */
    private fun walk(url: String, owner: String): List<String> {
        val ids = ArrayList<String>()
        var cursor: String? = null
        do {
            val request = get(url).apply { cursor?.let { param("cursor", it) } }
            val response = send(request, owner)
            assertThat(response.status).isEqualTo(200)
            val page = json(response)
            page.get("items").mapTo(ids) { it.get("journalId").asString() }
            cursor = page.get("nextCursor")?.takeUnless { it.isNull }?.asString()
        } while (cursor != null)
        return ids
    }

    /** 멱등 기록만 남고 본문이 사라진 자료 불일치. 응답은 다른 없는 저널과 같고, 로그와 지표로만 드러난다. */
    @Test
    fun replayWithoutBodyStaysNotFoundAndIsCounted() {
        val owner = "owner-orphan"
        val id = json(send(create("orphan"), owner)).get("journalId").asString()
        val key = mapOf("pk" to "USER#$owner", "sk" to "JOURNAL#$id").mapValues { AttributeValue.builder().s(it.value).build() }
        val table = context.environment.getRequiredProperty("finance.journal.idempotency.dynamodb.table-name")
        DynamoDbLocalFixture.clientForTest().deleteItem(DeleteItemRequest.builder().tableName(table).key(key).build())
        val orphans = context.getBean(MeterRegistry::class.java).get("ranikun.journal.idempotency.orphans")
            .tag("operation", "create").counter()
        assertThat(orphans.count()).isZero()

        assertProblem(send(create("orphan"), owner), 404, "journal_not_found")

        assertThat(orphans.count()).isEqualTo(1.0)
    }

    private fun assertProblem(response: MockHttpServletResponse, status: Int, code: String) {
        assertThat(response.status).isEqualTo(status)
        assertThat(json(response).get("code").asString()).isEqualTo(code)
    }

    private fun append(path: String, key: String, revision: Long, body: String = "돌아봄") = post(path)
        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
        .content("""{"sourceRevision":$revision,"body":"$body","nextCheck":"다음"}""")

    private fun create(key: String = "dynamo-life") = post("/finance/journals").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
        .content(
            """{"type":"study","title":"t","keyContent":"k","openQuestions":["q"],"occurredAt":"2026-08-12T14:30","timeZone":"Asia/Seoul"}""",
        )

    private fun createInvestment(key: String, minute: Int) = post("/finance/journals").header("Idempotency-Key", key)
        .contentType(MediaType.APPLICATION_JSON).content(
            """{"type":"investment","assetName":"asset-$minute","action":"buy","reasoning":"r","occurredAt":"2026-08-13T14:0$minute","timeZone":"Asia/Seoul"}""",
        )

    private fun edit(id: String, revision: Long) = patch("/finance/journals/$id").contentType(MediaType.APPLICATION_JSON)
        .content("""{"expectedRevision":$revision,"fields":{"title":"edited","keyContent":"k","openQuestions":[]}}""")

    private fun transition(id: String, action: String, revision: Long) = post("/finance/journals/$id/$action")
        .contentType(MediaType.APPLICATION_JSON).content("""{"expectedRevision":$revision}""")

    private fun send(request: MockHttpServletRequestBuilder, who: String = "owner-a"): MockHttpServletResponse {
        currentUser.id = who
        return mvc.perform(request).andReturn().response
    }

    private fun json(response: MockHttpServletResponse): JsonNode = mapper.readTree(response.contentAsString)

    /** 자격 증명을 찾지 않도록 DynamoDB Local 클라이언트를 우선 쓴다. 다른 시험과 함께 쓰는 객체라 컨텍스트가 닫지 않게 한다. */
    @TestConfiguration
    class LocalClientConfiguration {
        @Bean(destroyMethod = "")
        @Primary
        fun dynamoDbLocalClient(): DynamoDbClient = DynamoDbLocalFixture.clientForTest()

        @Bean
        @Primary
        fun switchableUser(): SwitchableUser = SwitchableUser()
    }

    class SwitchableUser : CurrentUserPort {
        @Volatile
        var id: String = "owner-a"

        override fun currentUserId(): IdentityUserId = IdentityUserId(id)
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun tableName(registry: DynamicPropertyRegistry) {
            val name by lazy { DynamoDbLocalFixture.newTableName() }
            registry.add("finance.journal.idempotency.dynamodb.table-name") { name }
        }
    }
}
