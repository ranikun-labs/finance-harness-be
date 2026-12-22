package labs.ranikun.finance.generalanalysis.adapter

import labs.ranikun.finance.generalanalysis.application.FinanceExecutionContextFactory
import labs.ranikun.finance.generalanalysis.application.FinanceSharedAiPort
import labs.ranikun.finance.generalanalysis.application.FinanceSharedAiRequestContext
import labs.ranikun.finance.generalanalysis.application.GeneralAnalysisExecutionPort
import labs.ranikun.finance.identity.application.IdentityUserId
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.convert.DurationStyle
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import java.net.URI
import java.time.Duration
import java.util.UUID

/** Opt-in Finance consumer wiring; it is unavailable on production profiles. */
@Configuration(proxyBeanMethods = false)
@Profile("!prod & !production & (local | test)")
@ConditionalOnProperty(prefix = "finance.shared-ai", name = ["enabled"], havingValue = "true")
class FinanceSharedAiHttpConfiguration {
    @Bean
    fun financeSharedAiPort(
        @Value("\${finance.shared-ai.base-url:}") baseUrl: String,
        @Value("\${finance.shared-ai.connect-timeout:PT1S}") connectTimeoutText: String,
        @Value("\${finance.shared-ai.total-timeout:PT5S}") totalTimeoutText: String,
    ): FinanceSharedAiPort {
        require(baseUrl.isNotBlank()) { "Finance Shared AI base URL must be configured when enabled." }
        val connectTimeout = parseTimeout("finance.shared-ai.connect-timeout", connectTimeoutText)
        val totalTimeout = parseTimeout("finance.shared-ai.total-timeout", totalTimeoutText)
        requireValidTimeouts(connectTimeout, totalTimeout)
        return FinanceSharedAiHttpClient(
            URI.create(baseUrl),
            totalTimeout = totalTimeout,
            connectTimeout = connectTimeout,
        )
    }

    @Bean
    fun financeExecutionContextFactory(
        @Value("\${finance.shared-ai.tenant-reference:}") tenantReference: String,
    ): FinanceExecutionContextFactory = LocalFinanceExecutionContextFactory(tenantReference)

    @Bean
    fun financeGeneralAnalysisExecutionPort(
        contextFactory: FinanceExecutionContextFactory,
        financeSharedAiPort: FinanceSharedAiPort,
    ): GeneralAnalysisExecutionPort = FinanceGeneralAnalysisExecutionAdapter(contextFactory, financeSharedAiPort)
}

/** Accepts Spring Boot duration forms such as `PT1S` and `1s`; the message names the key, never a secret. */
private fun parseTimeout(key: String, value: String): Duration =
    try {
        DurationStyle.detect(value).parse(value)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("$key must be a duration such as PT1S or 1s (value: $value).")
    }

/**
 * Fails startup only when the opt-in client is enabled. Messages name the key and value, never a secret.
 * Connect time must stay below total time so that the request budget is not consumed by connection setup alone.
 */
private fun requireValidTimeouts(connectTimeout: Duration, totalTimeout: Duration) {
    require(connectTimeout.isPositive) {
        "finance.shared-ai.connect-timeout must be a positive duration (value: $connectTimeout)."
    }
    require(totalTimeout.isPositive) {
        "finance.shared-ai.total-timeout must be a positive duration (value: $totalTimeout)."
    }
    require(connectTimeout < totalTimeout) {
        "finance.shared-ai.connect-timeout must be shorter than finance.shared-ai.total-timeout " +
            "(connect-timeout: $connectTimeout, total-timeout: $totalTimeout)."
    }
}

/** Uses only explicit local/test configuration for tenant scope; it never derives tenant from identity. */
internal class LocalFinanceExecutionContextFactory(
    tenantReference: String,
) : FinanceExecutionContextFactory {
    private val trustedTenantReference = tenantReference.also {
        require(it.isNotBlank()) { "Finance Shared AI tenant reference must be configured when enabled." }
    }

    override fun create(
        owner: IdentityUserId,
        questionId: UUID,
        checklistId: UUID,
        analysisRequestId: UUID,
    ) = FinanceSharedAiRequestContext(
        productReference = FINANCE_PRODUCT_REFERENCE,
        tenantReference = trustedTenantReference,
        resourceReferences = setOf("question:$questionId", "checklist:$checklistId"),
        principalReference = owner.value,
        requestReference = analysisRequestId.toString(),
        correlationReference = null,
        authorityReference = null,
    )

    private companion object {
        const val FINANCE_PRODUCT_REFERENCE = "finance"
    }
}
