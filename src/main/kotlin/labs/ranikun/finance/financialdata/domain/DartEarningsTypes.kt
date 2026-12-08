package labs.ranikun.finance.financialdata.domain

import java.math.BigDecimal
import java.time.LocalDate

/**
 * 값이 덮는 기간.
 * DART 가이드(fnlttSinglAcntAll, apiId=2019020): 분/반기 보고서 IS의 thstrm_amount는 3개월 금액이다.
 * 근거 URL: https://opendart.fss.or.kr/guide/detail.do?apiGrpCd=DS003&apiId=2019020
 */
enum class DartValueScope {
    ANNUAL_12M,
    QUARTER_3M,
}

/**
 * 회계 분기. 회계연도 기준이며 12월 결산이 아닌 회사는 달력 분기와 다를 수 있다.
 * Q4 단독 값은 지원하지 않는다(연간 사업보고서 값은 ANNUAL_12M, fiscalQuarter = null).
 */
enum class DartFiscalQuarter {
    Q1,
    Q2,
    Q3,
}

/**
 * DART 정기보고서 종류. reprt_code는 DART OpenAPI 고정값이다.
 * 분기 값 비교: Q1 → 없음(직전 분기는 전년 Q4라 단독 값이 없음), H1 → Q1, Q3 → H1, ANNUAL → 없음.
 */
enum class DartReportPeriod(
    val reprtCode: String,
    val valueScope: DartValueScope,
    val fiscalQuarter: DartFiscalQuarter?,
) {
    Q1("11013", DartValueScope.QUARTER_3M, DartFiscalQuarter.Q1),
    H1("11012", DartValueScope.QUARTER_3M, DartFiscalQuarter.Q2),
    Q3("11014", DartValueScope.QUARTER_3M, DartFiscalQuarter.Q3),
    ANNUAL("11011", DartValueScope.ANNUAL_12M, null),
}

/** 재무제표 구분. CFS=연결, OFS=별도. 자동 대체하지 않고 요청한 구분만 조회한다. */
enum class FsBasis(val fsDiv: String) {
    CONSOLIDATED("CFS"),
    SEPARATE("OFS"),
}

/**
 * 조회 상태.
 * OK: 핵심 계정 2종 모두 값 있음. PARTIAL: 한쪽만 값 있음(없는 쪽은 null).
 * NO_DATA: 핵심 계정 2종 모두 없음 또는 DART 013.
 * 그 밖의 상태는 수치를 만들지 않는다.
 */
enum class DartToolStatus {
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

data class DartEarningsRequest(
    /** DART 고유번호 8자리. */
    val corpCode: String,
    /** 회계연도(DART bsns_year). 12월 결산이 아닌 회사는 달력 연도와 다를 수 있다. */
    val bsnsYear: Int,
    val period: DartReportPeriod,
    val basis: FsBasis = FsBasis.CONSOLIDATED,
)

/** 한 보고서 기간의 수치. status가 OK·PARTIAL이 아니면 수치는 모두 null이다(값을 만들지 않는다). */
data class DartPeriodFigures(
    val status: DartToolStatus,
    /** 회계연도(DART bsns_year). */
    val bsnsYear: Int,
    val period: DartReportPeriod,
    val basis: FsBasis,
    /** 값이 덮는 기간. 분/반기 IS는 QUARTER_3M, 사업보고서는 ANNUAL_12M. */
    val valueScope: DartValueScope,
    /** 회계 분기(Q1·Q2·Q3). 연간 값이면 null. Q4 단독 값은 지원하지 않는다. */
    val fiscalQuarter: DartFiscalQuarter?,
    /** DART thstrm_nm 원문 라벨. 40자 이하, 문자·숫자·공백·.()-/ 만 통과, 아니면 null. */
    val reportedPeriodLabel: String?,
    val rceptNo: String?,
    val rceptDate: LocalDate?,
    val originalUrl: String?,
    /** 단위: KRW(원). */
    val revenueKrw: Long?,
    val operatingProfitKrw: Long?,
    val notes: List<String>,
)

/**
 * 비교 조회(직전 분기·전년 동기) 상태. 계약 v2 8.1절. 값이 null인 이유를 기계가 구분하게 한다.
 * `priorYear == null`만으로는 "해당 없음"과 "조회 못 함"을 구분할 수 없어서 이 상태를 따로 낸다.
 */
enum class DartComparisonStatus {
    /** 조회에 성공했고(OK·PARTIAL) 증감률을 계산했다. */
    COMPUTED,
    /** 비교 대상이 없다. 직전 분기는 Q1·ANNUAL에서 해당한다. */
    NOT_APPLICABLE,
    /** 조회했지만 사용할 수 없는 상태였다. 세부 원인은 해당 기간의 status에 있다. */
    FAILED,
    /** 앞 조회가 DART 한도 초과여서 이 비교를 조회하지 않았다. */
    SKIPPED_LIMIT_EXCEEDED,
    /**
     * 계약 6절 조회 마감 때문에 조회하지 않았다.
     * 시간 예산 구현은 아직 없으므로 현재 어떤 경로에서도 발생하지 않는다(DartEarningsToolTests에서 값 정의만 검증).
     */
    SKIPPED_TIME_BUDGET,
}

data class DartComparisonStatuses(
    val previousQuarter: DartComparisonStatus,
    val priorYear: DartComparisonStatus,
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
    /** 현재 기간을 못 받으면 비교를 시도하지 않으므로 null(계약 8.1 확정). */
    val comparisons: DartComparisonStatuses?,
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
    val currency: String?,
)

sealed interface DartStatementsResult {
    /** currency는 행들의 첫 번째 비어 있지 않은 통화 값(없으면 null). */
    data class Ok(val rceptNo: String?, val currency: String?, val rows: List<DartAccountRow>) : DartStatementsResult

    data class Failed(val status: DartToolStatus) : DartStatementsResult
}
