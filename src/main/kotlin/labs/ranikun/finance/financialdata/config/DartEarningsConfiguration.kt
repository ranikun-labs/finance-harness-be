package labs.ranikun.finance.financialdata.config

import labs.ranikun.finance.financialdata.adapter.DartOpenApiGateway
import labs.ranikun.finance.financialdata.adapter.DeterministicEarningsInterpretationAdapter
import labs.ranikun.finance.financialdata.application.DartEarningsQueryService
import labs.ranikun.finance.financialdata.application.DartEarningsTool
import labs.ranikun.finance.financialdata.application.EarningsInterpretationPort
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

/**
 * 기업 실적 질의(RPL-300 1단계) 배선. local/test/dev에서만 등록하며 prod·production에는 등록하지 않는다.
 * dev에서는 신뢰 컨텍스트(Gateway envelope)가 현재 사용자를 제공한다.
 * DART 키는 FINANCE_DART_API_KEY로만 받는다. 값이 비어 있으면 DART를 호출하지 않는다.
 * 해석 포트는 가짜 모델이다(실제 AI 연결은 2단계).
 */
@Configuration(proxyBeanMethods = false)
@Profile("!prod & !production & (local | test | dev)")
class DartEarningsConfiguration {

    @Bean
    fun dartEarningsTool(@Value("\${finance.dart.api-key:}") apiKey: String): DartEarningsTool =
        DartEarningsTool(gateway = DartOpenApiGateway(apiKey))

    @Bean
    fun earningsInterpretationPort(): EarningsInterpretationPort = DeterministicEarningsInterpretationAdapter()

    @Bean
    fun dartEarningsQueryService(
        tool: DartEarningsTool,
        interpreter: EarningsInterpretationPort,
        @Value("\${finance.dart.api-key:}") apiKey: String,
    ): DartEarningsQueryService = DartEarningsQueryService(
        tool = tool,
        dataSourceConfigured = apiKey.isNotBlank(),
        interpreter = interpreter,
    )
}
