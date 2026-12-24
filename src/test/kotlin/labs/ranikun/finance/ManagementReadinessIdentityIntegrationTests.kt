package labs.ranikun.finance

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import org.springframework.http.HttpStatus
import org.springframework.test.context.ActiveProfiles
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * RPL-645 후속: 컨테이너 상태 검사(readiness)가 신원 봉투 없이 통과해야 서버가 재시작되지 않는다.
 * - 관리 포트의 readiness: 신원 헤더 없이 200이어야 한다(관리 포트는 127.0.0.1에만 열린다).
 * - 업무 포트의 같은 경로: 공개되지 않는다. 신원 봉투 없이 403이어야 한다.
 * - 업무 포트의 신원 없는 업무 경로: 403이어야 한다(deny-by-default, 신원 검사를 약화하지 않는다).
 * 신원 필터는 finance-trusted-context-reference 프로필에서만 등록되므로 그 프로필을 켠다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test", "finance-trusted-context-reference")
class ManagementReadinessIdentityIntegrationTests {

    @Autowired
    lateinit var environment: Environment

    @Test
    fun `management readiness passes without identity while business port keeps the identity boundary`() {
        val managementPort = environment.getRequiredProperty("local.management.port").toInt()
        val applicationPort = environment.getRequiredProperty("local.server.port").toInt()
        assertThat(managementPort).isNotEqualTo(applicationPort)

        val readiness = get("http://127.0.0.1:$managementPort/actuator/health/readiness")
        assertThat(readiness.statusCode()).isEqualTo(HttpStatus.OK.value())
        assertThat(readiness.body()).contains("UP")

        val businessReadiness = get("http://127.0.0.1:$applicationPort/actuator/health/readiness")
        assertThat(businessReadiness.statusCode()).isEqualTo(HttpStatus.FORBIDDEN.value())
        assertThat(businessReadiness.body()).doesNotContain("UP")

        val businessRoute = get("http://127.0.0.1:$applicationPort/finance/journals/00000000-0000-0000-0000-000000000000")
        assertThat(businessRoute.statusCode()).isEqualTo(HttpStatus.FORBIDDEN.value())
    }

    private fun get(url: String): HttpResponse<String> =
        HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create(url)).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
}
