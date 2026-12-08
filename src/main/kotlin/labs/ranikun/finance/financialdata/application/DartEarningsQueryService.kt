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

/** 해석 결과. GENERATED일 때만 sections와 text를 채우고, 그 밖에는 sections=[], text=null이다(계약 2.1절). */
data class EarningsInterpretation(
    val status: EarningsInterpretationStatus,
    val text: String?,
    val sections: List<InterpretationSection> = emptyList(),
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
    /** 문장 조립기. 기본값은 운영 조립기이며, 테스트만 예외를 던지는 조립기를 넣는다(동작 기본값 불변). */
    private val composer: (List<String>?, EarningsFacts) -> EarningsInterpretation = { selected, facts ->
        EarningsSentenceComposer.compose(selected, facts)
    },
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
        val previousQuarter = analysis.previousQuarter
        val priorYear = analysis.priorYear
        val facts = EarningsFacts(
            stockCode = stockCode,
            bsnsYear = analysis.current.bsnsYear,
            period = period,
            basis = basis,
            valueScope = current.valueScope,
            fiscalQuarter = current.fiscalQuarter,
            revenueKrw = revenue,
            operatingProfitKrw = operatingProfit,
            previousQuarterOperatingProfitKrw = previousQuarter?.operatingProfitKrw,
            priorYearOperatingProfitKrw = priorYear?.operatingProfitKrw,
            comparisons = analysis.comparisons,
            operatingMarginPct = analysis.operatingMarginPct,
            // 영업이익 증감률 문장은 기준값이 양수이고 이번 값이 0 이상일 때만 쓴다(계약 규칙 7). 적자 축소가 "증가"로 읽히는 것을 막고,
            // 0원으로 줄어든 경우(-100.00%)는 감소로 쓴다. 기준이 0 이하면 방향을 정할 수 없어 생략한다.
            // metrics 응답 값은 바꾸지 않는다(외부 응답 구조·값 불변).
            revenueQoqPct = analysis.revenueQoqPct.takeIf { previousQuarter?.revenueKrw.isPositive() },
            operatingProfitQoqPct = analysis.operatingProfitQoqPct
                .takeIf { previousQuarter?.operatingProfitKrw.isPositive() && operatingProfit >= 0L },
            revenueYoyPct = analysis.revenueYoyPct.takeIf { priorYear?.revenueKrw.isPositive() },
            operatingProfitYoyPct = analysis.operatingProfitYoyPct
                .takeIf { priorYear?.operatingProfitKrw.isPositive() && operatingProfit >= 0L },
            receiptNo = current.rceptNo,
            originalUrl = current.originalUrl,
        )
        // 모델 예외 메시지는 버린다(외부 응답·키가 섞일 수 있음). 분류 결과만 남긴다.
        val selected = try {
            interpreter.selectTemplates(facts)
        } catch (_: Exception) {
            null
        }
        // 문장은 코드가 소유한 틀로만 만든다. 생성기 예외는 해석만 UNAVAILABLE로 두고 수치는 그대로 준다(계약 2.5절).
        return try {
            composer(selected, facts)
        } catch (_: Exception) {
            EarningsInterpretation(EarningsInterpretationStatus.UNAVAILABLE, null)
        }
    }

    private fun Long?.isPositive(): Boolean = this != null && this > 0L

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
