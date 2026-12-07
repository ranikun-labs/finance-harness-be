package labs.ranikun.finance.financialdata.application

import labs.ranikun.finance.financialdata.domain.DartAccountRow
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

/** 종목코드(6자리) → DART 고유번호(8자리) 매핑. 실제 corpCode.xml 적재는 후속 작업. */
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
                "요청 형식 오류(고유번호 8자리, 연도 $MIN_YEAR~$MAX_YEAR)",
            )
        }

        val current = fetchPeriod(request.corpCode, request.bsnsYear, request.period, request.basis)
        val notes = mutableListOf<String>()
        if (current.status != DartToolStatus.OK) {
            return assemble(request.corpCode, current, null, null, notes)
        }

        val previousSpec = previousQuarterOf(request.period, request.bsnsYear)
        val previous = previousSpec?.let { (period, year) ->
            fetchPeriod(request.corpCode, year, period, request.basis)
        }
        if (previousSpec == null) {
            notes += "직전 분기 비교 대상 아님(Q1·ANNUAL: 단독 분기 값 없음)"
        }
        val prior = fetchPeriod(request.corpCode, request.bsnsYear - 1, request.period, request.basis)

        val revenueQoq = if (previous?.status == DartToolStatus.OK) {
            changePct(current.revenueKrw, previous.revenueKrw)
        } else {
            null
        }
        val opQoq = if (previous?.status == DartToolStatus.OK) {
            changePct(current.operatingProfitKrw, previous.operatingProfitKrw)
        } else {
            null
        }
        if (previous != null && previous.status != DartToolStatus.OK) {
            notes += "직전 분기 조회 실패(${previous.status}): QoQ 미산출"
        }
        if (prior.status != DartToolStatus.OK) {
            notes += "전년 동기 조회 실패(${prior.status}): YoY 미산출"
        }

        val analysis = assemble(
            request.corpCode,
            current,
            previous,
            prior,
            notes,
            revenueQoq = revenueQoq,
            opQoq = opQoq,
            revenueYoy = if (prior.status == DartToolStatus.OK) changePct(current.revenueKrw, prior.revenueKrw) else null,
            opYoy = if (prior.status == DartToolStatus.OK) changePct(current.operatingProfitKrw, prior.operatingProfitKrw) else null,
        )
        return analysis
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

        val isRows = reply.rows.filter { it.sjDiv == INCOME_STATEMENT }
        val revenueRow = isRows.firstOrNull { it.accountId == REVENUE_ACCOUNT }
        val opRow = isRows.firstOrNull { it.accountId == OPERATING_PROFIT_ACCOUNT }
        val notes = mutableListOf<String>()

        val revenue = parseKrw(revenueRow?.thstrmAmount)
        val operatingProfit = parseKrw(opRow?.thstrmAmount)
        if (revenueRow == null) notes += "매출액 행 없음(IS, $REVENUE_ACCOUNT)"
        else if (revenue == null) notes += "매출액 값 결측"
        if (opRow == null) notes += "영업이익 행 없음(IS, $OPERATING_PROFIT_ACCOUNT)"
        else if (operatingProfit == null) notes += "영업이익 값 결측"

        val hasCumulativeField = listOfNotNull(revenueRow, opRow).any { !it.thstrmAddAmount.isNullOrBlank() }
        if (hasCumulativeField && period in setOf(DartReportPeriod.H1, DartReportPeriod.Q3)) {
            notes += "IS 누계 필드 존재: thstrm_amount를 해당 분기(3개월) 금액으로 가정. 실데이터 검증 전 가정"
        }

        val rceptNo = reply.rceptNo?.takeIf { RCEPT_NO.matches(it) }
        return DartPeriodFigures(
            status = DartToolStatus.OK,
            bsnsYear = year,
            period = period,
            basis = basis,
            reportedPeriodLabel = (revenueRow ?: opRow)?.thstrmName,
            rceptNo = rceptNo,
            rceptDate = rceptNo?.let { parseReceiptDate(it) },
            originalUrl = rceptNo?.let { "$DART_VIEWER_URL$it" },
            revenueKrw = revenue,
            operatingProfitKrw = operatingProfit,
            notes = notes,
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
        revenueQoq: BigDecimal? = null,
        opQoq: BigDecimal? = null,
        revenueYoy: BigDecimal? = null,
        opYoy: BigDecimal? = null,
    ): DartEarningsAnalysis {
        val margin = if (current.status == DartToolStatus.OK) {
            marginPct(current.operatingProfitKrw, current.revenueKrw)
        } else {
            null
        }
        if (current.status == DartToolStatus.OK && margin == null) {
            notes += "영업이익률 미산출(매출액 결측 또는 0 이하)"
        }
        return DartEarningsAnalysis(
            status = current.status,
            corpCode = corpCode,
            currency = "KRW",
            disclosureStatus = "CONFIRMED",
            current = current,
            previousQuarter = previous,
            priorYear = prior,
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
        return assemble(corpCode.orEmpty(), current, null, null, mutableListOf())
    }

    private companion object {
        const val MIN_YEAR = 2015
        const val MAX_YEAR = 2100
        const val INCOME_STATEMENT = "IS"
        const val REVENUE_ACCOUNT = "ifrs-full_Revenue"
        const val OPERATING_PROFIT_ACCOUNT = "dart_OperatingIncomeLoss"
        const val DART_VIEWER_URL = "https://dart.fss.or.kr/dsaf001/main.do?rcpNo="
        val CORP_CODE = Regex("\\d{8}")
        val RCEPT_NO = Regex("\\d{14}")
        val AMOUNT = Regex("-?\\d+")
        val KST: ZoneId = ZoneId.of("Asia/Seoul")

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
