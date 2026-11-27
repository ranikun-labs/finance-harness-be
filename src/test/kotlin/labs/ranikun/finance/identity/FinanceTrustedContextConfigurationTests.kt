package labs.ranikun.finance.identity

import labs.ranikun.finance.identity.adapter.TrustedContextCurrentUserAdapter
import labs.ranikun.finance.identity.application.CurrentUserPort
import labs.ranikun.finance.identity.config.FinanceTrustedContextConfiguration
import labs.ranikun.finance.identity.web.FinanceTrustedContextFilter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.boot.test.context.runner.ApplicationContextRunner

class FinanceTrustedContextConfigurationTests {

    private val runner = ApplicationContextRunner()
        .withUserConfiguration(FinanceTrustedContextConfiguration::class.java)

    @Test
    fun syntheticRouteOptInIsIgnoredWithoutTestProfile() {
        listOf("finance-trusted-context-reference" to false, "test,finance-trusted-context-reference" to true).forEach { (profiles, expected) ->
            runner.withPropertyValues(
                "spring.profiles.active=$profiles", "finance.auth.mode=trusted-context",
                "finance.auth.trusted-context.service-secret=$PUBLIC_DUMMY_SECRET",
                "finance.synthetic-journal-review.enabled=true",
            ).run { context ->
                assertThat(context).hasNotFailed()
                val filter = context.getBean(FilterRegistrationBean::class.java).filter as FinanceTrustedContextFilter
                val request = org.springframework.mock.web.MockHttpServletRequest("POST", "/finance/journals/00000000-0000-0000-0000-000000000000/synthetic-ai-review")
                request.addHeader(FinanceTrustedContextFilter.HEADER_VERSION, "1")
                request.addHeader(FinanceTrustedContextFilter.HEADER_SERVICE_ID, "gateway-app")
                request.addHeader(FinanceTrustedContextFilter.HEADER_SECRET, PUBLIC_DUMMY_SECRET)
                request.addHeader(FinanceTrustedContextFilter.HEADER_AUDIENCE, "finance-journal")
                request.addHeader(FinanceTrustedContextFilter.HEADER_SUBJECT, java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("owner".toByteArray()))
                val response = org.springframework.mock.web.MockHttpServletResponse()
                var called = false
                filter.doFilter(request, response, jakarta.servlet.FilterChain { _, _ -> called = true })
                assertThat(called).isEqualTo(expected)
                if (!called) assertThat(response.status).isEqualTo(403)
            }
        }
    }

    @Test
    fun referenceProfileRequiresExplicitTrustedModeAndRegistersFilterAndCurrentUserPort() {
        runner.withPropertyValues(
            "spring.profiles.active=finance-trusted-context-reference",
            "finance.auth.mode=trusted-context",
            "finance.auth.trusted-context.service-secret=$PUBLIC_DUMMY_SECRET",
        ).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).hasSingleBean(CurrentUserPort::class.java)
            assertThat(context).hasSingleBean(TrustedContextCurrentUserAdapter::class.java)
            assertThat(context).hasSingleBean(FilterRegistrationBean::class.java)
            assertThat(context.getBean(FilterRegistrationBean::class.java).filter)
                .isInstanceOf(FinanceTrustedContextFilter::class.java)
        }
    }

    @Test
    fun trustedModeWithoutExplicitReferenceProfileDoesNotRegisterReceiver() {
        runner.withPropertyValues(
            "finance.auth.mode=trusted-context",
            "finance.auth.trusted-context.service-secret=$PUBLIC_DUMMY_SECRET",
        ).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean(CurrentUserPort::class.java)
            assertThat(context).doesNotHaveBean(FilterRegistrationBean::class.java)
        }
    }

    @Test
    fun referenceProfileFailsClosedWhenModeOrCredentialIsMissing() {
        listOf(
            arrayOf("spring.profiles.active=finance-trusted-context-reference"),
            arrayOf(
                "spring.profiles.active=finance-trusted-context-reference",
                "finance.auth.mode=local",
                "finance.auth.trusted-context.service-secret=$PUBLIC_DUMMY_SECRET",
            ),
            arrayOf(
                "spring.profiles.active=finance-trusted-context-reference",
                "finance.auth.mode=trusted-context",
            ),
        ).forEach { properties ->
            runner.withPropertyValues(*properties).run { context ->
                assertThat(context).hasFailed()
            }
        }
    }

    @Test
    fun referenceProfileRejectsProductionAndLocalProfileMixes() {
        listOf(
            "finance-trusted-context-reference,production",
            "finance-trusted-context-reference,prod",
            "finance-trusted-context-reference,local",
        ).forEach { profiles ->
            runner.withPropertyValues(
                "spring.profiles.active=$profiles",
                "finance.auth.mode=trusted-context",
                "finance.auth.trusted-context.service-secret=$PUBLIC_DUMMY_SECRET",
            ).run { context ->
                assertThat(context).hasFailed()
            }
        }
    }

    @Test
    fun referenceProfileRejectsRawAndEffectiveProductionMarkersEvenWithLocalMarkers() {
        val cases = listOf(
            listOf("spring.profiles.active=finance-trusted-context-reference", "PLATFORM_ENVIRONMENT= Production "),
            listOf("spring.profiles.active=finance-trusted-context-reference", "platform.metrics.environment=PRoD"),
            listOf("spring.profiles.active=finance-trusted-context-reference", "FINANCE_METRICS_ENVIRONMENT=production"),
            listOf("spring.profiles.active=finance-trusted-context-reference", "management.metrics.tags.environment=production"),
            listOf(
                "spring.profiles.active=finance-trusted-context-reference,production",
                "PLATFORM_ENVIRONMENT=local",
                "platform.metrics.environment=local",
            ),
        )
        cases.forEach { extraProperties ->
            runner.withPropertyValues(
                "finance.auth.mode=trusted-context",
                "finance.auth.trusted-context.service-secret=$PUBLIC_DUMMY_SECRET",
                *extraProperties.toTypedArray(),
            ).run { context ->
                assertThat(context).hasFailed()
            }
        }
    }

    @Test
    fun devProfileRegistersReceiverOnlyWithExplicitCallerValue() {
        runner.withPropertyValues(
            "spring.profiles.active=dev",
            "finance.auth.mode=trusted-context",
            "finance.auth.trusted-context.service-secret=$PUBLIC_DUMMY_SECRET",
        ).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).hasSingleBean(TrustedContextCurrentUserAdapter::class.java)
            assertThat(context).hasSingleBean(FilterRegistrationBean::class.java)
        }
        listOf(
            arrayOf("spring.profiles.active=dev", "finance.auth.mode=trusted-context"),
            arrayOf("spring.profiles.active=dev", "finance.auth.mode=trusted-context",
                "finance.auth.trusted-context.service-secret=too-short"),
            arrayOf("spring.profiles.active=dev,production", "finance.auth.mode=trusted-context",
                "finance.auth.trusted-context.service-secret=$PUBLIC_DUMMY_SECRET"),
            arrayOf("spring.profiles.active=dev", "finance.auth.mode=trusted-context",
                "finance.auth.trusted-context.service-secret=$PUBLIC_DUMMY_SECRET",
                "FINANCE_METRICS_ENVIRONMENT=production"),
            arrayOf("spring.profiles.active=dev,local", "finance.auth.mode=trusted-context",
                "finance.auth.trusted-context.service-secret=$PUBLIC_DUMMY_SECRET"),
        ).forEach { properties ->
            runner.withPropertyValues(*properties).run { context ->
                assertThat(context).hasFailed()
            }
        }
    }

    companion object {
        private const val PUBLIC_DUMMY_SECRET =
            "Finance-D1-Reference-Public-Dummy-Secret-Do-Not-Use-In-Production-2026"
    }
}
