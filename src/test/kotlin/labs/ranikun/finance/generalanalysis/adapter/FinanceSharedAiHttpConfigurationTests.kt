package labs.ranikun.finance.generalanalysis.adapter

import labs.ranikun.finance.generalanalysis.application.FinanceExecutionContextFactory
import labs.ranikun.finance.generalanalysis.application.FinanceSharedAiPort
import labs.ranikun.finance.generalanalysis.application.GeneralAnalysisExecutionPort
import labs.ranikun.finance.identity.application.IdentityUserId
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner

class FinanceSharedAiHttpConfigurationTests {
    @Test
    fun `local test defaults keep deterministic executor and shared HTTP off`() {
        runner("test").run { context ->
            assertThat(context.startupFailure).isNull()
            assertThat(context.getBeansOfType(GeneralAnalysisExecutionPort::class.java)).hasSize(1)
            assertThat(context.getBean(GeneralAnalysisExecutionPort::class.java))
                .isInstanceOf(DeterministicGeneralAnalysisExecutionAdapter::class.java)
            assertThat(context.getBeansOfType(FinanceSharedAiPort::class.java)).isEmpty()
        }
    }

    @Test
    fun `local opt in selects HTTP executor and uses explicit tenant property`() {
        runner(
            "local",
            "finance.shared-ai.enabled=true",
            "finance.shared-ai.base-url=http://127.0.0.1:8080",
            "finance.shared-ai.tenant-reference=tenant:explicit-local-test",
        ).run { context ->
            assertThat(context.startupFailure).isNull()
            assertThat(context.getBeansOfType(GeneralAnalysisExecutionPort::class.java)).hasSize(1)
            assertThat(context.getBean(GeneralAnalysisExecutionPort::class.java))
                .isInstanceOf(FinanceGeneralAnalysisExecutionAdapter::class.java)
            assertThat(context.getBeansOfType(DeterministicGeneralAnalysisExecutionAdapter::class.java)).isEmpty()
            assertThat(context.getBeansOfType(FinanceSharedAiPort::class.java)).hasSize(1)
            val requestContext = context.getBean(FinanceExecutionContextFactory::class.java).create(
                IdentityUserId("test-principal"),
                java.util.UUID.fromString("00000000-0000-0000-0000-000000000001"),
                java.util.UUID.fromString("00000000-0000-0000-0000-000000000002"),
                java.util.UUID.fromString("00000000-0000-0000-0000-000000000003"),
            )
            assertThat(requestContext.tenantReference).isEqualTo("tenant:explicit-local-test")
            assertThat(requestContext.principalReference).isEqualTo("test-principal")
        }
    }

    @Test
    fun `production profile never creates the outbound HTTP bean`() {
        runner(
            "production,local",
            "finance.shared-ai.enabled=true",
            "finance.shared-ai.base-url=http://127.0.0.1:8080",
            "finance.shared-ai.tenant-reference=tenant:must-not-activate",
        ).run { context ->
            assertThat(context.startupFailure).isNull()
            assertThat(context.getBeansOfType(FinanceSharedAiPort::class.java)).isEmpty()
            assertThat(context.getBeansOfType(GeneralAnalysisExecutionPort::class.java)).isEmpty()
        }
    }

    @Test
    fun `prod test profiles never create the outbound HTTP bean`() {
        runner(
            "prod,test",
            "finance.shared-ai.enabled=true",
            "finance.shared-ai.base-url=http://127.0.0.1:8080",
            "finance.shared-ai.tenant-reference=tenant:must-not-activate",
        ).run { context ->
            assertThat(context.startupFailure).isNull()
            assertThat(context.getBeansOfType(FinanceSharedAiPort::class.java)).isEmpty()
            assertThat(context.getBeansOfType(GeneralAnalysisExecutionPort::class.java)).isEmpty()
        }
    }

    @Test
    fun `enabled local client fails startup without an explicit tenant`() {
        runner(
            "local",
            "finance.shared-ai.enabled=true",
            "finance.shared-ai.base-url=http://127.0.0.1:8080",
        ).run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasMessageContaining("tenant reference must be configured")
        }
    }

    @Test
    fun `enabled client without timeout properties starts with the documented local defaults`() {
        runner(
            "local",
            "finance.shared-ai.enabled=true",
            "finance.shared-ai.base-url=http://127.0.0.1:8080",
            "finance.shared-ai.tenant-reference=tenant:explicit-local-test",
        ).run { context ->
            assertThat(context.startupFailure).isNull()
            assertThat(context.getBeansOfType(FinanceSharedAiPort::class.java)).hasSize(1)
        }
    }

    @Test
    fun `enabled client accepts explicit timeouts when connect is shorter than total`() {
        runner(
            "local",
            "finance.shared-ai.enabled=true",
            "finance.shared-ai.base-url=http://127.0.0.1:8080",
            "finance.shared-ai.tenant-reference=tenant:explicit-local-test",
            "finance.shared-ai.connect-timeout=PT2S",
            "finance.shared-ai.total-timeout=PT30S",
        ).run { context ->
            assertThat(context.startupFailure).isNull()
            assertThat(context.getBeansOfType(FinanceSharedAiPort::class.java)).hasSize(1)
        }
    }

    @Test
    fun `enabled client fails startup for non-positive timeouts and names only the key and value`() {
        listOf(
            "finance.shared-ai.connect-timeout=PT0S" to "finance.shared-ai.connect-timeout must be a positive duration",
            "finance.shared-ai.connect-timeout=PT-1S" to "finance.shared-ai.connect-timeout must be a positive duration",
            "finance.shared-ai.total-timeout=PT0S" to "finance.shared-ai.total-timeout must be a positive duration",
        ).forEach { (property, message) ->
            runner(
                "local",
                "finance.shared-ai.enabled=true",
                "finance.shared-ai.base-url=http://127.0.0.1:8080",
                "finance.shared-ai.tenant-reference=tenant:explicit-local-test",
                property,
            ).run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure).hasMessageContaining(message)
            }
        }
    }

    @Test
    fun `enabled client fails startup when connect timeout is not shorter than total timeout`() {
        listOf("PT5S" to "PT5S", "PT6S" to "PT5S").forEach { (connect, total) ->
            runner(
                "local",
                "finance.shared-ai.enabled=true",
                "finance.shared-ai.base-url=http://127.0.0.1:8080",
                "finance.shared-ai.tenant-reference=tenant:explicit-local-test",
                "finance.shared-ai.connect-timeout=$connect",
                "finance.shared-ai.total-timeout=$total",
            ).run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure).hasMessageContaining(
                    "finance.shared-ai.connect-timeout must be shorter than finance.shared-ai.total-timeout",
                )
                assertThat(context.startupFailure).hasMessageContaining("connect-timeout: PT")
                assertThat(context.startupFailure?.message.orEmpty()).doesNotContain("tenant:explicit-local-test")
            }
        }
    }

    @Test
    fun `disabled client ignores invalid timeout values so default off behavior is unchanged`() {
        runner(
            "local",
            "finance.shared-ai.connect-timeout=PT0S",
            "finance.shared-ai.total-timeout=PT-5S",
        ).run { context ->
            assertThat(context.startupFailure).isNull()
            assertThat(context.getBeansOfType(FinanceSharedAiPort::class.java)).isEmpty()
        }
    }

    private fun runner(profile: String, vararg propertyValues: String) = ApplicationContextRunner()
        .withUserConfiguration(
            FinanceSharedAiHttpConfiguration::class.java,
            DeterministicGeneralAnalysisExecutionAdapter::class.java,
        )
        .withInitializer { context -> context.environment.setActiveProfiles(*profile.split(',').toTypedArray()) }
        .withPropertyValues(*propertyValues)
}
