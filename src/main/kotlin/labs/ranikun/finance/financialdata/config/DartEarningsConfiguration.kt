package labs.ranikun.finance.financialdata.config

import labs.ranikun.finance.financialdata.adapter.DartOpenApiGateway
import labs.ranikun.finance.financialdata.adapter.DeterministicEarningsInterpretationAdapter
import labs.ranikun.finance.financialdata.application.DartEarningsQueryGuard
import labs.ranikun.finance.financialdata.application.DartEarningsQueryService
import labs.ranikun.finance.financialdata.application.DartEarningsRateLimiter
import labs.ranikun.finance.financialdata.application.DartEarningsResultCache
import labs.ranikun.finance.financialdata.application.DartCorpCodeCatalog
import labs.ranikun.finance.financialdata.application.DartEarningsTool
import labs.ranikun.finance.financialdata.application.EarningsInterpretationPort
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import java.time.Clock
import java.time.Duration

/**
 * 기업 실적 질의(RPL-300 1단계) 배선. local/test/dev에서만 등록하며 prod·production에는 등록하지 않는다.
 * dev에서는 신뢰 컨텍스트(Gateway envelope)가 현재 사용자를 제공한다.
 * DART 키는 FINANCE_DART_API_KEY로만 받는다. 값이 비어 있으면 DART를 호출하지 않는다.
 * 해석 문장은 코드가 모두 만든다. 해석 포트는 모델을 호출하지 않는 결정적 구현이다(계약 2절 결정 G, AI 연결은 계약 5절 조건 후).
 * 종목→고유번호 매핑은 클래스패스 회사 사전(finance/dart/corp-codes.tsv)에서 읽는다. 파일이 비어 있으면 UNKNOWN_COMPANY다.
 */
@Configuration(proxyBeanMethods = false)
@Profile("!prod & !production & (local | test | dev)")
class DartEarningsConfiguration {

    @Bean
    fun dartCorpCodeCatalog(): DartCorpCodeCatalog = DartCorpCodeCatalog.loadFromClasspath()

    @Bean
    fun dartEarningsTool(
        @Value("\${finance.dart.api-key:}") apiKey: String,
        catalog: DartCorpCodeCatalog,
    ): DartEarningsTool = DartEarningsTool(
        gateway = DartOpenApiGateway(apiKey),
        companyCodes = catalog.companyCodeMap(),
    )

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

    /**
     * DART 호출량 보호(RPL-331): 결과 캐시 + 사용자별 호출 제한 + 같은 키 single-flight.
     * 값은 계약 "호출 제한과 캐시"의 Owner 확정값이며 설정으로 바꿀 수 있다.
     */
    @Bean
    fun dartEarningsQueryGuard(
        service: DartEarningsQueryService,
        @Value("\${finance.dart.api-key:}") apiKey: String,
        @Value("\${finance.dart.cache.ttl-seconds:86400}") cacheTtlSeconds: Long,
        @Value("\${finance.dart.cache.max-entries:500}") cacheMaxEntries: Int,
        @Value("\${finance.dart.rate-limit.per-minute:5}") perMinute: Int,
        @Value("\${finance.dart.rate-limit.per-day:30}") perDay: Int,
    ): DartEarningsQueryGuard {
        val clock = Clock.systemUTC()
        return DartEarningsQueryGuard(
            service = service,
            dataSourceConfigured = apiKey.isNotBlank(),
            cache = DartEarningsResultCache(Duration.ofSeconds(cacheTtlSeconds), cacheMaxEntries, clock),
            limiter = DartEarningsRateLimiter(perMinute, perDay, clock),
        )
    }
}
