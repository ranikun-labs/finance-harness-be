package labs.ranikun.finance.financialdata.application

import labs.ranikun.finance.financialdata.domain.DartComparisonStatus
import labs.ranikun.finance.financialdata.domain.DartComparisonStatuses
import labs.ranikun.finance.financialdata.domain.DartEarningsAnalysis
import labs.ranikun.finance.financialdata.domain.DartEarningsRequest
import labs.ranikun.finance.financialdata.domain.DartPeriodFigures
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.DartStatementsResult
import labs.ranikun.finance.financialdata.domain.DartToolStatus
import labs.ranikun.finance.financialdata.domain.FsBasis
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** DART 재무제표 조회 포트. 구현체는 키·URL·원문 응답을 외부로 노출하지 않아야 한다. */
fun interface DartStatementsGateway {
    fun fetchStatements(corpCode: String, bsnsYear: Int, reprtCode: String, fsDiv: String): DartStatementsResult
}

/** 종목코드(6자리) → DART 고유번호(8자리) 매핑. 값은 DartCorpCodeCatalog가 클래스패스 파일에서 읽어 주입한다. 파일에 항목이 없으면 모든 요청이 UNKNOWN_COMPANY다(계약 3.1절). */
class DartCompanyCodeMap(entries: Map<String, String>) {
    private val corpCodeByStockCode: Map<String, String> = entries.entries.associate { (stock, corp) ->
        require(STOCK_CODE.matches(stock.trim())) { "종목코드 형식 오류" }
        require(CORP_CODE.matches(corp.trim())) { "고유번호 형식 오류" }
        stock.trim() to corp.trim()
    }

    fun corpCodeFor(stockCode: String): String? {
        val normalized = stockCode.trim()
        if (!STOCK_CODE.matches(normalized)) return null
        return corpCodeByStockCode[normalized]
    }

    private companion object {
        val STOCK_CODE = Regex("\\d{6}")
        val CORP_CODE = Regex("\\d{8}")
    }
}

/**
 * 기업·기간의 earnings 1종(매출액·영업이익)을 DART에서 조회하고 QoQ·YoY·영업이익률을 코드로 계산한다.
 * AI는 이 결과를 해석만 하며, 계산 값은 이 클래스가 만든다.
 */
class DartEarningsTool(
    private val gateway: DartStatementsGateway,
    private val companyCodes: DartCompanyCodeMap = DartCompanyCodeMap(emptyMap()),
    private val clock: Clock = Clock.systemUTC(),
) {
    fun analyzeByStockCode(
        stockCode: String,
        bsnsYear: Int,
        period: DartReportPeriod,
        basis: FsBasis = FsBasis.CONSOLIDATED,
    ): DartEarningsAnalysis {
        val corpCode = companyCodes.corpCodeFor(stockCode)
            ?: return rejected(DartToolStatus.UNKNOWN_COMPANY, null, bsnsYear, period, basis, "종목코드 매핑 없음")
        return analyze(DartEarningsRequest(corpCode, bsnsYear, period, basis))
    }

    fun analyze(request: DartEarningsRequest): DartEarningsAnalysis {
        if (!CORP_CODE.matches(request.corpCode) || request.bsnsYear !in MIN_YEAR..MAX_YEAR) {
            return rejected(
                DartToolStatus.INVALID_REQUEST,
                request.corpCode,
                request.bsnsYear,
                request.period,
                request.basis,
                "요청 형식 오류(고유번호 8자리, 회계연도 $MIN_YEAR~$MAX_YEAR)",
            )
        }

        val current = fetchPeriod(request.corpCode, request.bsnsYear, request.period, request.basis)
        val notes = mutableListOf<String>()
        if (!current.status.isUsable()) {
            // 현재 기간을 못 받으면 비교를 시도하지 않는다. 비교 상태는 null(계약 8.1).
            return assemble(request.corpCode, current, null, null, notes, comparisons = null)
        }

        val previousSpec = previousQuarterOf(request.period, request.bsnsYear)
        val previous = previousSpec?.let { (period, year) ->
            fetchPeriod(request.corpCode, year, period, request.basis)
        }
        if (previousSpec == null) {
            notes += "직전 분기 비교 대상 아님(Q1·ANNUAL: 단독 분기 값 없음)"
        }

        // 한도 초과가 나오면 추가 호출을 멈춘다(DART 일일 한도 보호).
        val previousLimited = previous?.status == DartToolStatus.LIMIT_EXCEEDED
        val prior = if (previousLimited) {
            notes += "직전 분기 한도 초과: 이후 호출 중단, 전년 동기 미조회"
            null
        } else {
            fetchPeriod(request.corpCode, request.bsnsYear - 1, request.period, request.basis)
        }

        if (previous != null && !previous.status.isUsable()) {
            notes += "직전 분기 조회 실패(${previous.status}): QoQ 미산출"
        }
        if (prior != null && !prior.status.isUsable()) {
            notes += "전년 동기 조회 실패(${prior.status}): YoY 미산출"
        }

        val usablePrevious = previous?.takeIf { it.status.isUsable() }
        val usablePrior = prior?.takeIf { it.status.isUsable() }
        // 값이 null인 이유를 구분한다: 해당 없음 / 조회 실패 / 앞 조회 한도 초과로 건너뜀.
        val comparisons = DartComparisonStatuses(
            previousQuarter = when {
                previousSpec == null -> DartComparisonStatus.NOT_APPLICABLE
                usablePrevious != null -> DartComparisonStatus.COMPUTED
                else -> DartComparisonStatus.FAILED
            },
            priorYear = when {
                previousLimited -> DartComparisonStatus.SKIPPED_LIMIT_EXCEEDED
                usablePrior != null -> DartComparisonStatus.COMPUTED
                else -> DartComparisonStatus.FAILED
            },
        )
        return assemble(
            request.corpCode,
            current,
            previous,
            prior,
            notes,
            comparisons = comparisons,
            revenueQoq = usablePrevious?.let { changePct(current.revenueKrw, it.revenueKrw) },
            opQoq = usablePrevious?.let { changePct(current.operatingProfitKrw, it.operatingProfitKrw) },
            revenueYoy = usablePrior?.let { changePct(current.revenueKrw, it.revenueKrw) },
            opYoy = usablePrior?.let { changePct(current.operatingProfitKrw, it.operatingProfitKrw) },
        )
    }

    private fun fetchPeriod(corpCode: String, year: Int, period: DartReportPeriod, basis: FsBasis): DartPeriodFigures {
        val reply = try {
            gateway.fetchStatements(corpCode, year, period.reprtCode, basis.fsDiv)
        } catch (_: Exception) {
            // 예외 메시지에 키/URL이 섞일 수 있으므로 메시지를 버리고 분류 코드만 남긴다.
            DartStatementsResult.Failed(DartToolStatus.UPSTREAM_ERROR)
        }
        return when (reply) {
            is DartStatementsResult.Failed -> emptyFigures(reply.status, year, period, basis)
            is DartStatementsResult.Ok -> figuresFrom(reply, year, period, basis)
        }
    }

    private fun figuresFrom(
        reply: DartStatementsResult.Ok,
        year: Int,
        period: DartReportPeriod,
        basis: FsBasis,
    ): DartPeriodFigures {
        if (reply.rows.isEmpty()) return emptyFigures(DartToolStatus.NO_DATA, year, period, basis)
        if (reply.currency != REPORT_CURRENCY) {
            return emptyFigures(DartToolStatus.UNSUPPORTED_CURRENCY, year, period, basis).copy(
                notes = listOf(
                    if (reply.currency.isNullOrBlank()) {
                        "통화 미확인: 응답에 통화가 없어 KRW를 확인할 수 없음"
                    } else {
                        "통화 미지원: KRW만 지원(응답 통화 ${safeCurrencyCode(reply.currency)})"
                    },
                ),
            )
        }

        val isRows = reply.rows.filter { it.sjDiv == INCOME_STATEMENT }
        val revenueRow = isRows.firstOrNull { it.accountId == REVENUE_ACCOUNT }
        val opRow = isRows.firstOrNull { it.accountId == OPERATING_PROFIT_ACCOUNT }
        val revenue = parseKrw(revenueRow?.thstrmAmount)
        val operatingProfit = parseKrw(opRow?.thstrmAmount)

        val notes = mutableListOf<String>()
        if (revenueRow == null) notes += "매출액 행 없음(IS, $REVENUE_ACCOUNT)"
        else if (revenue == null) notes += "매출액 값 결측"
        if (opRow == null) notes += "영업이익 행 없음(IS, $OPERATING_PROFIT_ACCOUNT)"
        else if (operatingProfit == null) notes += "영업이익 값 결측"

        val status = when {
            revenue == null && operatingProfit == null -> DartToolStatus.NO_DATA
            revenue == null || operatingProfit == null -> DartToolStatus.PARTIAL
            else -> DartToolStatus.OK
        }
        if (status == DartToolStatus.NO_DATA) {
            notes += "핵심 계정(매출액·영업이익) 모두 결측"
        }
        if (period == DartReportPeriod.H1 || period == DartReportPeriod.Q3) {
            notes += "DART 가이드: 분/반기 IS thstrm_amount = 3개월 금액 (근거: $DART_GUIDE_URL)"
        }

        val rceptNo = reply.rceptNo?.takeIf { RCEPT_NO.matches(it) }
        val label = (revenueRow ?: opRow)?.thstrmName?.takeIf { LABEL.matches(it) }
        if (status == DartToolStatus.NO_DATA) {
            return emptyFigures(status, year, period, basis).copy(notes = notes.toList())
        }
        return DartPeriodFigures(
            status = status,
            bsnsYear = year,
            period = period,
            basis = basis,
            valueScope = period.valueScope,
            fiscalQuarter = period.fiscalQuarter,
            reportedPeriodLabel = label,
            rceptNo = rceptNo,
            rceptDate = rceptNo?.let { parseReceiptDate(it) },
            originalUrl = rceptNo?.let { "$DART_VIEWER_URL$it" },
            revenueKrw = revenue,
            operatingProfitKrw = operatingProfit,
            notes = notes.toList(),
        )
    }

    private fun emptyFigures(
        status: DartToolStatus,
        year: Int,
        period: DartReportPeriod,
        basis: FsBasis,
    ): DartPeriodFigures = DartPeriodFigures(
        status = status,
        bsnsYear = year,
        period = period,
        basis = basis,
        valueScope = period.valueScope,
        fiscalQuarter = period.fiscalQuarter,
        reportedPeriodLabel = null,
        rceptNo = null,
        rceptDate = null,
        originalUrl = null,
        revenueKrw = null,
        operatingProfitKrw = null,
        notes = listOf("조회 상태: $status"),
    )

    private fun assemble(
        corpCode: String,
        current: DartPeriodFigures,
        previous: DartPeriodFigures?,
        prior: DartPeriodFigures?,
        notes: MutableList<String>,
        comparisons: DartComparisonStatuses?,
        revenueQoq: BigDecimal? = null,
        opQoq: BigDecimal? = null,
        revenueYoy: BigDecimal? = null,
        opYoy: BigDecimal? = null,
    ): DartEarningsAnalysis {
        val margin = if (current.status.isUsable()) {
            marginPct(current.operatingProfitKrw, current.revenueKrw)
        } else {
            null
        }
        if (current.status.isUsable() && margin == null) {
            notes += if (current.operatingProfitKrw == null) {
                "영업이익률 미산출: 영업이익 결측"
            } else {
                "영업이익률 미산출: 매출액 결측 또는 0 이하"
            }
        }
        return DartEarningsAnalysis(
            status = current.status,
            corpCode = corpCode,
            currency = REPORT_CURRENCY,
            disclosureStatus = "CONFIRMED",
            current = current,
            previousQuarter = previous,
            priorYear = prior,
            comparisons = comparisons,
            operatingMarginPct = margin,
            revenueQoqPct = revenueQoq,
            operatingProfitQoqPct = opQoq,
            revenueYoyPct = revenueYoy,
            operatingProfitYoyPct = opYoy,
            notes = notes.toList(),
            retrievedAtKst = ZonedDateTime.now(clock).withZoneSameInstant(KST).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        )
    }

    private fun rejected(
        status: DartToolStatus,
        corpCode: String?,
        year: Int,
        period: DartReportPeriod,
        basis: FsBasis,
        note: String,
    ): DartEarningsAnalysis {
        val current = emptyFigures(status, year, period, basis).copy(notes = listOf(note))
        return assemble(corpCode.orEmpty(), current, null, null, mutableListOf(), comparisons = null)
    }

    private companion object {
        const val MIN_YEAR = 2015
        const val MAX_YEAR = 2100
        const val REPORT_CURRENCY = "KRW"
        const val INCOME_STATEMENT = "IS"
        const val REVENUE_ACCOUNT = "ifrs-full_Revenue"
        const val OPERATING_PROFIT_ACCOUNT = "dart_OperatingIncomeLoss"
        const val DART_VIEWER_URL = "https://dart.fss.or.kr/dsaf001/main.do?rcpNo="
        const val DART_GUIDE_URL = "https://opendart.fss.or.kr/guide/detail.do?apiGrpCd=DS003&apiId=2019020"
        val CORP_CODE = Regex("\\d{8}")
        val RCEPT_NO = Regex("\\d{14}")
        val AMOUNT = Regex("-?\\d+")
        val CURRENCY_CODE = Regex("[A-Z]{3}")
        val LABEL = Regex("[\\p{L}\\p{N} .()\\-/]{1,40}")
        val KST: ZoneId = ZoneId.of("Asia/Seoul")

        /** 값을 산출할 수 있는 상태인지. PARTIAL은 있는 값만 쓰고 없는 쪽은 null로 둔다. */
        fun DartToolStatus.isUsable(): Boolean = this == DartToolStatus.OK || this == DartToolStatus.PARTIAL

        /** 로그·노트에 임의 문자열을 그대로 싣지 않도록 3자리 대문자 통화 코드만 통과시킨다. */
        fun safeCurrencyCode(raw: String?): String =
            if (raw != null && CURRENCY_CODE.matches(raw)) raw else "비정형"

        /** 같은 연도 안의 직전 분기 보고서. Q1·ANNUAL은 단독 분기 값이 없어 null. */
        fun previousQuarterOf(period: DartReportPeriod, year: Int): Pair<DartReportPeriod, Int>? = when (period) {
            DartReportPeriod.H1 -> DartReportPeriod.Q1 to year
            DartReportPeriod.Q3 -> DartReportPeriod.H1 to year
            DartReportPeriod.Q1, DartReportPeriod.ANNUAL -> null
        }

        fun parseKrw(raw: String?): Long? {
            if (raw.isNullOrBlank()) return null
            val cleaned = raw.trim().replace(",", "")
            if (cleaned == "-" || !AMOUNT.matches(cleaned)) return null
            return cleaned.toLongOrNull()
        }

        fun parseReceiptDate(rceptNo: String): LocalDate? = try {
            LocalDate.parse(rceptNo.substring(0, 8), DateTimeFormatter.BASIC_ISO_DATE)
        } catch (_: Exception) {
            null
        }

        /** (current − base) / |base| × 100. base가 null이거나 0이면 산출하지 않는다. */
        fun changePct(current: Long?, base: Long?): BigDecimal? {
            if (current == null || base == null || base == 0L) return null
            return BigDecimal(current - base)
                .multiply(HUNDRED)
                .divide(BigDecimal(Math.abs(base)), 2, RoundingMode.HALF_UP)
        }

        /** 영업이익 / 매출액 × 100. 매출액이 0 이하이면 산출하지 않는다. */
        fun marginPct(operatingProfit: Long?, revenue: Long?): BigDecimal? {
            if (operatingProfit == null || revenue == null || revenue <= 0L) return null
            return BigDecimal(operatingProfit)
                .multiply(HUNDRED)
                .divide(BigDecimal(revenue), 2, RoundingMode.HALF_UP)
        }

        val HUNDRED: BigDecimal = BigDecimal(100)
    }
}
