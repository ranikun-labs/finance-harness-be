package labs.ranikun.finance.identity

import labs.ranikun.finance.TestcontainersConfiguration
import labs.ranikun.finance.identity.adapter.LocalDevCurrentUserAdapter
import labs.ranikun.finance.identity.adapter.TrustedContextCurrentUserAdapter
import labs.ranikun.finance.identity.application.CurrentUserPort
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * The dev profile must boot with the trusted-context receiver (no fixture profile, no local adapter),
 * and direct requests without the Gateway envelope must be refused on every Finance route.
 */
@AutoConfigureMockMvc
@SpringBootTest(
    properties = [
        "finance.auth.trusted-context.service-secret=Finance-Dev-Test-Only-Public-Dummy-Secret-2026",
        // 키 미설정 경로를 결정적으로 검증하려고 환경변수 값을 덮어쓴다.
        "finance.dart.api-key=",
    ],
)
@Import(TestcontainersConfiguration::class)
@ActiveProfiles("dev")
class FinanceDevProfileContextTests {

    @Autowired
    lateinit var currentUserPort: CurrentUserPort

    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var environment: Environment

    @Test
    fun devProfileWiresTrustedContextAndNoLocalIdentityAdapter() {
        assertThat(currentUserPort).isInstanceOf(TrustedContextCurrentUserAdapter::class.java)
        assertThat(currentUserPort).isNotInstanceOf(LocalDevCurrentUserAdapter::class.java)
    }

    @Test
    fun directRequestsWithoutGatewayEnvelopeAreRefusedOnJournalAndGeneralAnalysisRoutes() {
        mockMvc.perform(get("/finance/journals"))
            .andExpect(status().isForbidden)
            .andExpect(content().json("""{"code":"untrusted_finance_context"}"""))
        mockMvc.perform(post("/finance/journals").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isForbidden)
        mockMvc.perform(post("/finance/general-analysis/questions").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isForbidden)
            .andExpect(content().json("""{"code":"untrusted_finance_context"}"""))
    }

    @Test
    fun devProfileServesDartAnalysisForTrustedUserAndReportsMissingKeyWithoutFailing() {
        val secret = environment.getRequiredProperty("finance.auth.trusted-context.service-secret")
        val subject = Base64.getUrlEncoder().withoutPadding().encodeToString("dev-user".toByteArray(StandardCharsets.UTF_8))
        mockMvc.perform(
            post("/finance/dart-earnings/analysis")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"stockCode":"900001","bsnsYear":2025,"period":"Q3","basis":"CONSOLIDATED"}""")
                .header("X-Finance-Context-Version", "1")
                .header("X-Finance-Service-Id", "gateway-app")
                .header("X-Finance-Service-Secret", secret)
                .header("X-Finance-Audience", "finance-journal")
                .header("X-Finance-Subject", subject),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("DATA_SOURCE_NOT_CONFIGURED"))
            .andExpect(jsonPath("$.interpretation.status").value("SKIPPED"))
    }

    @Test
    fun devProfileDartAnalysisWithoutEnvelopeIsRefused() {
        mockMvc.perform(
            post("/finance/dart-earnings/analysis")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"stockCode":"900001","bsnsYear":2025,"period":"Q3"}"""),
        )
            .andExpect(status().isForbidden)
            .andExpect(content().json("""{"code":"untrusted_finance_context"}"""))
    }
}
