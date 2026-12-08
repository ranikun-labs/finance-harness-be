package labs.ranikun.finance.financialdata.web

import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import labs.ranikun.finance.financialdata.application.DartEarningsQueryGuard
import labs.ranikun.finance.financialdata.application.DartEarningsQueryResult
import labs.ranikun.finance.financialdata.application.DartEarningsRateLimitExceeded
import labs.ranikun.finance.financialdata.application.EarningsQueryStatus
import labs.ranikun.finance.financialdata.domain.DartEarningsAnalysis
import labs.ranikun.finance.financialdata.domain.DartPeriodFigures
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.FsBasis
import labs.ranikun.finance.identity.application.CurrentUserPort
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.http.converter.HttpMessageNotReadableException
import java.math.BigDecimal

/** 요청. stockCode는 6자리 종목코드, bsnsYear는 회계연도(2015~2100). */
data class DartEarningsAnalysisRequest(
    @field:Pattern(regexp = "\\d{6}") val stockCode: String,
    @field:Min(2015) @field:Max(2100) val bsnsYear: Int,
    @field:NotNull val period: DartReportPeriod,
    val basis: FsBasis = FsBasis.CONSOLIDATED,
)

data class DartEarningsRequestEcho(
    val stockCode: String,
    val bsnsYear: Int,
    val period: DartReportPeriod,
    val basis: FsBasis,
)

data class DartPeriodFiguresResponse(
    val status: String,
    val bsnsYear: Int,
    val period: DartReportPeriod,
    val valueScope: String,
    val fiscalQuarter: String?,
    val reportedPeriodLabel: String?,
    val revenueKrw: Long?,
    val operatingProfitKrw: Long?,
    val rceptNo: String?,
    val rceptDate: String?,
    val originalUrl: String?,
    val notes: List<String>,
)

data class DartMetricsResponse(
    val operatingMarginPct: BigDecimal?,
    val revenueQoqPct: BigDecimal?,
    val operatingProfitQoqPct: BigDecimal?,
    val revenueYoyPct: BigDecimal?,
    val operatingProfitYoyPct: BigDecimal?,
)

/** 해석 문장 한 개. kind는 FACT·INTERPRETATION·UNKNOWN, templateId는 계약 2.1~2.3절의 틀 ID다. */
data class InterpretationSectionResponse(
    val kind: String,
    val templateId: String,
    val text: String,
)

/** 해석. text는 sections를 공백으로 이은 값이다(GENERATED가 아니면 sections=[], text=null). text 필드는 하위호환용으로 유지한다. */
data class InterpretationResponse(
    val status: String,
    val text: String?,
    val sections: List<InterpretationSectionResponse>,
)

/** 비교 조회 상태(계약 v2 8.1). 값은 DartComparisonStatus 이름이다. 현재 기간 실패 또는 데이터 소스 미설정이면 응답 전체가 null이다. */
data class DartComparisonStatusesResponse(
    val previousQuarter: String,
    val priorYear: String,
)

data class DartEarningsAnalysisResponse(
    val status: EarningsQueryStatus,
    val disclaimer: String,
    val request: DartEarningsRequestEcho,
    val currency: String?,
    val disclosureStatus: String?,
    val current: DartPeriodFiguresResponse?,
    val previousQuarter: DartPeriodFiguresResponse?,
    val priorYear: DartPeriodFiguresResponse?,
    val comparisons: DartComparisonStatusesResponse?,
    val metrics: DartMetricsResponse?,
    val notes: List<String>,
    val retrievedAtKst: String?,
    val interpretation: InterpretationResponse,
)

data class DartEarningsErrorResponse(val code: String, val message: String)

/**
 * 기업 실적 조회 API(RPL-300 1단계). 계약: docs/contracts/dart-earnings-interpretation-v2.md.
 * 인증: 현재 사용자(CurrentUserPort)가 있어야 한다. 익명 요청은 거부된다.
 */
@RestController
@Profile("!prod & !production & (local | test | dev)")
@RequestMapping("/finance/dart-earnings")
class DartEarningsController(
    private val guard: DartEarningsQueryGuard,
    private val currentUser: CurrentUserPort,
) {
    @PostMapping("/analysis")
    fun analyze(@Valid @RequestBody request: DartEarningsAnalysisRequest): ResponseEntity<DartEarningsAnalysisResponse> {
        val userId = currentUser.currentUserId()
        val result = guard.query(userId.value, request.stockCode, request.bsnsYear, request.period, request.basis)
        return ResponseEntity.ok(result.toResponse(request))
    }

    @ExceptionHandler(MethodArgumentNotValidException::class, HttpMessageNotReadableException::class)
    fun invalidRequest(): ResponseEntity<DartEarningsErrorResponse> = ResponseEntity
        .status(HttpStatus.BAD_REQUEST)
        .body(DartEarningsErrorResponse(code = "INVALID_REQUEST", message = "요청 형식이 올바르지 않습니다."))

    /** 사용자별 DART 호출 제한 초과(RPL-331). DART를 호출하지 않은 상태다. */
    @ExceptionHandler(DartEarningsRateLimitExceeded::class)
    fun rateLimited(e: DartEarningsRateLimitExceeded): ResponseEntity<DartEarningsErrorResponse> = ResponseEntity
        .status(HttpStatus.TOO_MANY_REQUESTS)
        .header(HttpHeaders.RETRY_AFTER, e.retryAfterSeconds.toString())
        .body(DartEarningsErrorResponse(code = "RATE_LIMITED", message = "DART 조회 호출 한도를 넘었습니다. 잠시 후 다시 시도하세요."))

    private fun DartEarningsQueryResult.toResponse(request: DartEarningsAnalysisRequest): DartEarningsAnalysisResponse {
        return DartEarningsAnalysisResponse(
            status = status,
            disclaimer = DISCLAIMER,
            request = DartEarningsRequestEcho(request.stockCode, request.bsnsYear, request.period, request.basis),
            currency = analysis?.currency,
            disclosureStatus = analysis?.disclosureStatus,
            current = analysis?.current?.toResponse(),
            previousQuarter = analysis?.previousQuarter?.toResponse(),
            priorYear = analysis?.priorYear?.toResponse(),
            comparisons = analysis?.comparisons?.let {
                DartComparisonStatusesResponse(previousQuarter = it.previousQuarter.name, priorYear = it.priorYear.name)
            },
            metrics = analysis?.let {
                DartMetricsResponse(
                    operatingMarginPct = it.operatingMarginPct,
                    revenueQoqPct = it.revenueQoqPct,
                    operatingProfitQoqPct = it.operatingProfitQoqPct,
                    revenueYoyPct = it.revenueYoyPct,
                    operatingProfitYoyPct = it.operatingProfitYoyPct,
                )
            },
            notes = analysis?.notes ?: listOf("DART 데이터 소스 미설정: 조회를 수행하지 않았습니다."),
            retrievedAtKst = analysis?.retrievedAtKst,
            interpretation = InterpretationResponse(
                status = interpretation.status.name,
                text = interpretation.text,
                sections = interpretation.sections.map { InterpretationSectionResponse(it.kind.name, it.templateId, it.text) },
            ),
        )
    }

    private fun DartPeriodFigures.toResponse() = DartPeriodFiguresResponse(
        status = status.name,
        bsnsYear = bsnsYear,
        period = period,
        valueScope = valueScope.name,
        fiscalQuarter = fiscalQuarter?.name,
        reportedPeriodLabel = reportedPeriodLabel,
        revenueKrw = revenueKrw,
        operatingProfitKrw = operatingProfitKrw,
        rceptNo = rceptNo,
        rceptDate = rceptDate?.toString(),
        originalUrl = originalUrl,
        notes = notes,
    )

    private companion object {
        const val DISCLAIMER =
            "DART 공시 수치를 코드로 계산하고 요약한 정보입니다. 투자 권유가 아니며 매수·매도 판단을 제공하지 않습니다."
    }
}
