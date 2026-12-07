package labs.ranikun.finance.financialdata.application

import labs.ranikun.finance.financialdata.domain.DartEarningsAnalysis
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.DartToolStatus
import labs.ranikun.finance.financialdata.domain.FsBasis

/** API 최상위 상태. DART Tool 상태 + 데이터 소스 미설정. */
enum class EarningsQueryStatus {
    DATA_SOURCE_NOT_CONFIGURED,
    OK,
    PARTIAL,
    NO_DATA,
    LIMIT_EXCEEDED,
    KEY_ERROR,
    INVALID_REQUEST,
    UNKNOWN_COMPANY,
    UNSUPPORTED_CURRENCY,
    UPSTREAM_MAINTENANCE,
    UPSTREAM_ERROR,
}

data class EarningsInterpretation(
    val status: EarningsInterpretationStatus,
    val text: String?,
)

data class DartEarningsQueryResult(
    val status: EarningsQueryStatus,
    /** DATA_SOURCE_NOT_CONFIGURED면 null. 그 밖에는 Tool 결과(상태가 실패여도 노트 포함). */
    val analysis: DartEarningsAnalysis?,
    val interpretation: EarningsInterpretation,
)

/**
 * 기업 실적 질의 오케스트레이션: DartEarningsTool이 계산하고, 해석 포트는 그 결과를 설명만 한다.
 * - dataSourceConfigured=false면 DART를 호출하지 않는다(가짜 데이터를 만들지 않는다).
 * - 해석은 OK 상태(매출·영업이익 모두 있음)에서만 시도한다.
 */
class DartEarningsQueryService(
    private val tool: DartEarningsTool,
    private val dataSourceConfigured: Boolean,
    private val interpreter: EarningsInterpretationPort,
) {
    fun query(stockCode: String, bsnsYear: Int, period: DartReportPeriod, basis: FsBasis): DartEarningsQueryResult {
        if (!dataSourceConfigured) {
            return DartEarningsQueryResult(
                status = EarningsQueryStatus.DATA_SOURCE_NOT_CONFIGURED,
                analysis = null,
                interpretation = EarningsInterpretation(EarningsInterpretationStatus.SKIPPED, null),
            )
        }
        val analysis = tool.analyzeByStockCode(stockCode, bsnsYear, period, basis)
        val interpretation = if (analysis.status == DartToolStatus.OK) {
            interpret(stockCode, analysis, period, basis)
        } else {
            EarningsInterpretation(EarningsInterpretationStatus.SKIPPED, null)
        }
        return DartEarningsQueryResult(analysis.status.toQueryStatus(), analysis, interpretation)
    }

    private fun interpret(
        stockCode: String,
        analysis: DartEarningsAnalysis,
        period: DartReportPeriod,
        basis: FsBasis,
    ): EarningsInterpretation {
        val current = analysis.current
        val revenue = current.revenueKrw ?: return EarningsInterpretation(EarningsInterpretationStatus.SKIPPED, null)
        val operatingProfit = current.operatingProfitKrw ?: return EarningsInterpretation(EarningsInterpretationStatus.SKIPPED, null)
        val facts = EarningsFacts(
            stockCode = stockCode,
            bsnsYear = analysis.current.bsnsYear,
            period = period,
            basis = basis,
            revenueKrw = revenue,
            operatingProfitKrw = operatingProfit,
            operatingMarginPct = analysis.operatingMarginPct,
            revenueQoqPct = analysis.revenueQoqPct,
            operatingProfitQoqPct = analysis.operatingProfitQoqPct,
            revenueYoyPct = analysis.revenueYoyPct,
            operatingProfitYoyPct = analysis.operatingProfitYoyPct,
            receiptNo = current.rceptNo,
            originalUrl = current.originalUrl,
        )
        // 모델 예외 메시지는 버린다(외부 응답·키가 섞일 수 있음). 분류 결과만 남긴다.
        val text = try {
            interpreter.interpret(facts)
        } catch (_: Exception) {
            null
        }
        val status = EarningsInterpretationGuard.verdict(text, facts)
        return EarningsInterpretation(
            status = status,
            text = if (status == EarningsInterpretationStatus.GENERATED) text else null,
        )
    }

    private fun DartToolStatus.toQueryStatus(): EarningsQueryStatus = when (this) {
        DartToolStatus.OK -> EarningsQueryStatus.OK
        DartToolStatus.PARTIAL -> EarningsQueryStatus.PARTIAL
        DartToolStatus.NO_DATA -> EarningsQueryStatus.NO_DATA
        DartToolStatus.LIMIT_EXCEEDED -> EarningsQueryStatus.LIMIT_EXCEEDED
        DartToolStatus.KEY_ERROR -> EarningsQueryStatus.KEY_ERROR
        DartToolStatus.INVALID_REQUEST -> EarningsQueryStatus.INVALID_REQUEST
        DartToolStatus.UNKNOWN_COMPANY -> EarningsQueryStatus.UNKNOWN_COMPANY
        DartToolStatus.UNSUPPORTED_CURRENCY -> EarningsQueryStatus.UNSUPPORTED_CURRENCY
        DartToolStatus.UPSTREAM_MAINTENANCE -> EarningsQueryStatus.UPSTREAM_MAINTENANCE
        DartToolStatus.UPSTREAM_ERROR -> EarningsQueryStatus.UPSTREAM_ERROR
    }
}
