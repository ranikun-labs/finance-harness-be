package labs.ranikun.finance.lambda

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementPortType
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.ClassPathResource

/**
 * Docker 없이 도는 설정 시험(RPL-637). 실제 파일 application.yml 과 application-lambda.yml 을 읽어
 * lambda 프로필의 관리 포트 종류를 확인한다. 설정이 바뀌어 관리 HTTP가 다시 켜지면 이 시험이 먼저 실패한다.
 */
class LambdaManagementConfigTest {

    @Test
    fun lambdaProfileDisablesTheManagementServer() {
        val environment = lambdaEnvironment()

        assertThat(ManagementPortType.get(environment)).isEqualTo(ManagementPortType.DISABLED)
        // 관리 주소는 기본 설정(127.0.0.1)이 남아 있어도 DISABLED에서는 검사되지 않는다. 포트가 바뀌면 이 값이 함께 문제가 된다.
        assertThat(environment.getProperty("management.server.port")).isEqualTo("-1")
    }

    @Test
    fun ecsDefaultKeepsASeparateManagementPort() {
        // 대조군: 기본 설정(ECS)은 관리 포트를 따로 연다. 이 값이 DISABLED로 바뀌면 ECS 설정이 건드려진 것이다.
        val environment = StandardEnvironment()
        loadInto(environment, "application.yml", first = false)

        assertThat(ManagementPortType.get(environment)).isEqualTo(ManagementPortType.DIFFERENT)
    }

    private fun lambdaEnvironment(): StandardEnvironment {
        val environment = StandardEnvironment()
        environment.setActiveProfiles("lambda")
        loadInto(environment, "application-lambda.yml", first = true)
        loadInto(environment, "application.yml", first = false)
        return environment
    }

    private fun loadInto(environment: StandardEnvironment, name: String, first: Boolean) {
        val sources = YamlPropertySourceLoader().load(name, ClassPathResource(name))
        sources.forEach { source ->
            if (first) environment.propertySources.addFirst(source) else environment.propertySources.addLast(source)
        }
    }
}
