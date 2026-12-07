package labs.ranikun.finance.financialdata.application

import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.FsBasis
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * 해석 모델(AI)에 넘기는 입력. DartEarningsTool이 코드로 계산한 값과 출처만 담는다.
 * 원문 공시 전체·API 키·요청 URL은 담지 않는다.
 */
data class EarningsFacts(
    val stockCode: String,
    val bsnsYear: Int,
    val period: DartReportPeriod,
    val basis: FsBasis,
    val revenueKrw: Long,
    val operatingProfitKrw: Long,
    val operatingMarginPct: BigDecimal?,
    val revenueQoqPct: BigDecimal?,
    val operatingProfitQoqPct: BigDecimal?,
    val revenueYoyPct: BigDecimal?,
    val operatingProfitYoyPct: BigDecimal?,
    val receiptNo: String?,
    val originalUrl: String?,
) {
    /** 모델 입력 텍스트. 해석 문장의 숫자는 이 텍스트에 있는 숫자로만 허용된다. */
    fun render(): String = buildString {
        appendLine("[재무 사실 - 코드가 계산한 값만 사용, 새 수치 생성 금지]")
        appendLine("종목코드: $stockCode")
        appendLine("회계연도: $bsnsYear")
        appendLine("보고서: ${period.periodLabel()} (값 범위: ${period.scopeLabel()})")
        appendLine("재무제표: ${basis.basisLabel()}")
        appendLine("매출액: ${formatKrw(revenueKrw)}")
        appendLine("영업이익: ${formatKrw(operatingProfitKrw)}")
        operatingMarginPct?.let { appendLine("영업이익률: ${formatPct(it)}") }
        revenueQoqPct?.let { appendLine("직전 분기 대비 매출액 증감률: ${formatPct(it)}") }
        operatingProfitQoqPct?.let { appendLine("직전 분기 대비 영업이익 증감률: ${formatPct(it)}") }
        revenueYoyPct?.let { appendLine("전년 동기 대비 매출액 증감률: ${formatPct(it)}") }
        operatingProfitYoyPct?.let { appendLine("전년 동기 대비 영업이익 증감률: ${formatPct(it)}") }
        receiptNo?.let { appendLine("근거 접수번호: $it") }
        originalUrl?.let { appendLine("근거 URL: $it") }
    }

    /** 해석 문장 작성용 표기. 숫자 표기는 render()와 같은 함수를 쓴다. */
    fun periodLabel(): String = period.periodLabel()
}

/** 해석 모델 포트. 구현체는 EarningsFacts만 받는다. null은 모델 응답 없음(UNAVAILABLE). */
fun interface EarningsInterpretationPort {
    fun interpret(facts: EarningsFacts): String?
}

enum class EarningsInterpretationStatus {
    /** 검증을 통과한 해석 문장이 응답에 포함됨. */
    GENERATED,

    /** 해석 대상이 아님(수치 불완전·데이터 소스 미설정 등). 문장 없음. */
    SKIPPED,

    /** 모델 호출 실패 또는 빈 응답. 문장 없음. */
    UNAVAILABLE,

    /** 입력 수치에 없는 숫자가 문장에 있어 버림. */
    OMITTED_NUMERIC_MISMATCH,

    /** 매수·매도 권유 등 정책 위반 표현이 있어 버림. */
    OMITTED_POLICY_VIOLATION,
}

/**
 * 해석 문장 검증기. 문장은 "계산 결과를 풀어 쓴 것"만 허용한다.
 * - 숫자: 문장의 모든 숫자가 EarningsFacts.render()에 있어야 한다(모델이 숫자를 새로 만들면 버림).
 * - 정책: 매수·매도 권유 표현이 있으면 버림(정책 위반은 숫자 검사보다 먼저 본다).
 */
object EarningsInterpretationGuard {
    private val NUMBER = Regex("\\d[\\d,]*(?:\\.\\d+)?")
    private val FORBIDDEN_PHRASE = Regex(
        "매수|매도|사세요|파세요|담으세요|사야|팔아야|추천|목표가|손절|보유를? 권|유망|수익 보장|" +
            "buy|sell|recommend|target price|stop.?loss",
        RegexOption.IGNORE_CASE,
    )

    fun verdict(text: String?, facts: EarningsFacts): EarningsInterpretationStatus {
        if (text.isNullOrBlank()) return EarningsInterpretationStatus.UNAVAILABLE
        if (FORBIDDEN_PHRASE.containsMatchIn(text)) return EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION
        val allowed = numbersIn(facts.render())
        if (!allowed.containsAll(numbersIn(text))) return EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH
        return EarningsInterpretationStatus.GENERATED
    }

    private fun numbersIn(text: String): Set<String> =
        NUMBER.findAll(text).map { it.value.replace(",", "") }.toSet()
}

/** 한 자리 소수가 아닌 고정 2자리 표기. 해석 문장과 입력 텍스트가 같은 표기를 쓰게 한다. */
internal fun formatPct(value: BigDecimal): String =
    value.setScale(2, RoundingMode.HALF_UP).toPlainString() + "%"

internal fun formatKrw(value: Long): String = String.format(Locale.ROOT, "%,d", value) + "원"

private fun DartReportPeriod.periodLabel(): String = when (this) {
    DartReportPeriod.Q1 -> "1분기"
    DartReportPeriod.H1 -> "반기"
    DartReportPeriod.Q3 -> "3분기"
    DartReportPeriod.ANNUAL -> "사업연도"
}

private fun DartReportPeriod.scopeLabel(): String = when (this) {
    DartReportPeriod.ANNUAL -> "12개월"
    else -> "분기 3개월"
}

private fun FsBasis.basisLabel(): String = when (this) {
    FsBasis.CONSOLIDATED -> "연결(CFS)"
    FsBasis.SEPARATE -> "별도(OFS)"
}
