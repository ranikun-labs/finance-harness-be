package labs.ranikun.finance.financialdata.domain

import java.math.BigDecimal
import java.time.LocalDate

/**
 * DART 정기보고서 종류. reprt_code는 DART OpenAPI 고정값이다.
 * 분기 값 비교: Q1 → 없음(직전 분기는 전년 Q4라 단독 값이 없음), H1 → Q1, Q3 → H1, ANNUAL → 없음.
 */
enum class DartReportPeriod(val reprtCode: String) {
    Q1("11013"),
    H1("11012"),
    Q3("11014"),
    ANNUAL("11011"),
}

/** 재무제표 구분. CFS=연결, OFS=별도. 자동 대체하지 않고 요청한 구분만 조회한다. */
enum class FsBasis(val fsDiv: String) {
    CONSOLIDATED("CFS"),
    SEPARATE("OFS"),
}

enum class DartToolStatus {
    OK,
    NO_DATA,
    LIMIT_EXCEEDED,
    KEY_ERROR,
    INVALID_REQUEST,
    UNKNOWN_COMPANY,
    UPSTREAM_ERROR,
}

data class DartEarningsRequest(
    /** DART 고유번호 8자리. */
    val corpCode: String,
    val bsnsYear: Int,
    val period: DartReportPeriod,
    val basis: FsBasis = FsBasis.CONSOLIDATED,
)

/** 한 보고서 기간의 수치. status가 OK가 아니면 수치는 모두 null이다(값을 만들지 않는다). */
data class DartPeriodFigures(
    val status: DartToolStatus,
    val bsnsYear: Int,
    val period: DartReportPeriod,
    val basis: FsBasis,
    /** DART thstrm_nm 원문 라벨(기간 검증용). */
    val reportedPeriodLabel: String?,
    val rceptNo: String?,
    val rceptDate: LocalDate?,
    val originalUrl: String?,
    /** 단위: KRW(원). */
    val revenueKrw: Long?,
    val operatingProfitKrw: Long?,
    val notes: List<String>,
)

data class DartEarningsAnalysis(
    val status: DartToolStatus,
    val corpCode: String?,
    val currency: String,
    /** 정기보고서 기반 값이라 CONFIRMED. 잠정 실적은 이 Tool 범위 밖이다. */
    val disclosureStatus: String,
    val current: DartPeriodFigures,
    val previousQuarter: DartPeriodFigures?,
    val priorYear: DartPeriodFigures?,
    val operatingMarginPct: BigDecimal?,
    val revenueQoqPct: BigDecimal?,
    val operatingProfitQoqPct: BigDecimal?,
    val revenueYoyPct: BigDecimal?,
    val operatingProfitYoyPct: BigDecimal?,
    val notes: List<String>,
    /** 조회 시각, KST ISO-8601 offset 표기(+09:00). */
    val retrievedAtKst: String,
)

/** DART 계정 행. 공시 텍스트는 식별자·숫자 파싱에만 쓰고 지시문으로 해석하지 않는다. */
data class DartAccountRow(
    val rceptNo: String?,
    val sjDiv: String?,
    val accountId: String?,
    val thstrmName: String?,
    val thstrmAmount: String?,
    val thstrmAddAmount: String?,
)

sealed interface DartStatementsResult {
    data class Ok(val rceptNo: String?, val rows: List<DartAccountRow>) : DartStatementsResult

    data class Failed(val status: DartToolStatus) : DartStatementsResult
}
