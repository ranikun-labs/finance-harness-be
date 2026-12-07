package labs.ranikun.finance.financialdata

import labs.ranikun.finance.financialdata.application.DartEarningsQueryService
import labs.ranikun.finance.financialdata.config.DartEarningsConfiguration
import labs.ranikun.finance.financialdata.web.DartEarningsController
import labs.ranikun.finance.identity.application.CurrentUserPort
import labs.ranikun.finance.identity.application.IdentityUserId
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.util.function.Supplier

/**
 * 프로필 게이트 고정: DART 실적 분석 빈은 local/test/dev에서만 등록되고 prod·production에서는 없어야 한다.
 */
class DartEarningsProfileGateTests {

    private val runner = ApplicationContextRunner()
        .withUserConfiguration(DartEarningsConfiguration::class.java, DartEarningsController::class.java)
        .withBean(CurrentUserPort::class.java, Supplier<CurrentUserPort> {
            object : CurrentUserPort {
                override fun currentUserId() = IdentityUserId("test-user")
            }
        })
        .withPropertyValues("finance.dart.api-key=")

    @Test
    fun prodProfileDoesNotRegisterDartEarningsController() {
        runner.withPropertyValues("spring.profiles.active=prod").run { ctx ->
            ctx.assertThat().doesNotHaveBean(DartEarningsController::class.java)
            ctx.assertThat().doesNotHaveBean(DartEarningsQueryService::class.java)
        }
    }

    @Test
    fun productionProfileDoesNotRegisterDartEarningsController() {
        runner.withPropertyValues("spring.profiles.active=production").run { ctx ->
            ctx.assertThat().doesNotHaveBean(DartEarningsController::class.java)
            ctx.assertThat().doesNotHaveBean(DartEarningsQueryService::class.java)
        }
    }

    @Test
    fun prodCombinedWithDevDoesNotRegisterDartEarningsController() {
        runner.withPropertyValues("spring.profiles.active=dev,prod").run { ctx ->
            ctx.assertThat().doesNotHaveBean(DartEarningsController::class.java)
        }
    }

    @Test
    fun devProfileRegistersDartEarningsController() {
        runner.withPropertyValues("spring.profiles.active=dev").run { ctx ->
            ctx.assertThat().hasSingleBean(DartEarningsController::class.java)
            ctx.assertThat().hasSingleBean(DartEarningsQueryService::class.java)
        }
    }

    @Test
    fun localAndTestProfilesStillRegisterDartEarningsController() {
        runner.withPropertyValues("spring.profiles.active=local").run { ctx ->
            ctx.assertThat().hasSingleBean(DartEarningsController::class.java)
        }
        runner.withPropertyValues("spring.profiles.active=test").run { ctx ->
            ctx.assertThat().hasSingleBean(DartEarningsController::class.java)
        }
    }
}
