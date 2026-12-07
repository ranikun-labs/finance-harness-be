package labs.ranikun.finance.financialdata.application

import labs.ranikun.finance.common.policy.FinanceAdvicePhrases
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
    /**
     * 모델 입력 텍스트(사람이 읽는 용도). 검증기의 허용 숫자는 이 텍스트가 아니라 사실 필드에서 만든다.
     * 라벨("3개월" 등)의 숫자는 허용 근거가 되지 않는다.
     */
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
 * 해석 문장 검증기(fail-closed). 문장은 "계산 결과를 풀어 쓴 것"만 허용한다.
 * - 정책: 투자 권유·전망 표현은 숫자 검사보다 먼저 본다(FinanceAdvicePhrases 공통 어휘).
 * - 숫자 대상: 사실 필드(매출·영업이익·영업이익률·증감률·회계연도·접수번호)에서 만든 정확한 표기만 허용한다.
 *   render() 전체 텍스트는 허용 근거로 쓰지 않는다. 그 안의 "3개월"·"12개월" 같은 라벨 숫자가 통과하는 것을 막는다.
 * - 항목 묶기: 숫자는 바로 앞 항목 문맥(매출액·영업이익·영업이익률·증감률, 직전 분기/전년 동기)의 값과만 맞아야 한다.
 *   그래서 "영업이익은 1,100,000원"처럼 매출 값을 영업이익 자리에 쓰면 버린다.
 * - 부호: 표기 그대로 비교하므로 "-5.00%"를 "5.00%"로 바꾸면 불일치다. 증가·감소 방향어가 부호와 모순되면 버린다.
 * - 표기 방어: ASCII가 아닌 숫자(전각 등), 유니코드 마이너스·△·▲, 한글 수사 금액("백만원")은 검사 전에 거부한다.
 *
 * 숨은 한계: 문장 분해는 규칙 기반이라 문장 구조를 완전히 이해하지 못한다. 항목 문맥이 없는 숫자는 거부로 막지만,
 * 한 문장에 상반된 방향어가 섞이면 보수적으로 버린다. 완전한 보장은 자리표시자 방식(모델은 문장 틀만, 숫자는 코드가 채움)에서만 가능하다(2단계 검토).
 */
object EarningsInterpretationGuard {
    private val POLICY_PATTERN = Regex(
        "${FinanceAdvicePhrases.KOREAN}|${FinanceAdvicePhrases.ENGLISH}",
        RegexOption.IGNORE_CASE,
    )
    private val NUMBER_TOKEN = Regex("([-+]?)(\\d{1,3}(?:,\\d{3})+|\\d+)(\\.\\d+)?")
    private val SENTENCE_BOUNDARY = Regex("(?<=[.!?。])(?!\\d)|\\n")
    private val NON_ASCII_SIGN = Regex("[\\u2212\\uFF0D\\uFF0B\\u2010-\\u2015\\u25B2\\u25B3]")
    private val KOREAN_NUMERAL_AMOUNT = Regex("[일이삼사오육칠팔구십백천만억조]+\\s*(?:원|%|퍼센트)")
    private val SUBJECT = Regex("영업이익률|영업이익|매출액|매출")
    private val PERIOD = Regex("직전 분기|전년 동기")
    private val UP_WORD = Regex("증가|상승|늘어|확대")
    private val DOWN_WORD = Regex("감소|하락|줄어|축소")

    fun verdict(text: String?, facts: EarningsFacts): EarningsInterpretationStatus {
        if (text.isNullOrBlank()) return EarningsInterpretationStatus.UNAVAILABLE
        if (POLICY_PATTERN.containsMatchIn(text)) return EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION
        if (!numbersBoundToFacts(text, facts)) return EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH
        return EarningsInterpretationStatus.GENERATED
    }

    private fun numbersBoundToFacts(text: String, facts: EarningsFacts): Boolean {
        if (text.any { it.isDigit() && it !in '0'..'9' }) return false
        if (NON_ASCII_SIGN.containsMatchIn(text)) return false
        if (KOREAN_NUMERAL_AMOUNT.containsMatchIn(text)) return false
        // 보고서 기간 라벨(예: "3분기")은 사실 필드에서 나온 표기라 숫자 검사에서 뺀다. 그 밖의 숫자는 그대로 검사한다.
        val body = text.replace(facts.periodLabel(), " ")
        return body.split(SENTENCE_BOUNDARY).all { sentenceBoundToFacts(it, facts) }
    }

    private fun sentenceBoundToFacts(sentence: String, facts: EarningsFacts): Boolean {
        val upWord = UP_WORD.containsMatchIn(sentence)
        val downWord = DOWN_WORD.containsMatchIn(sentence)
        var segmentStart = 0
        for (match in NUMBER_TOKEN.findAll(sentence)) {
            val segment = sentence.substring(segmentStart, match.range.first)
            val prefix = sentence.substring(0, match.range.first)
            segmentStart = match.range.last + 1
            val literal = (if (match.groupValues[1] == "-") "-" else "") +
                match.groupValues[2].replace(",", "") + match.groupValues[3]
            val binding = bind(segment, prefix, facts)
            if (literal !in binding.allowed) return false
            if (binding.bound && literal.startsWith("-") && upWord) return false
            if (binding.growth && !literal.startsWith("-") && literal.any { it in '1'..'9' } && downWord) return false
        }
        return true
    }

    private class Binding(val allowed: Set<String>, val bound: Boolean, val growth: Boolean)

    /** 숫자 앞 구간(segment)의 항목 문맥으로 허용 표기를 정한다. 문맥이 없으면 회계연도·접수번호만 허용한다. */
    private fun bind(segment: String, prefix: String, facts: EarningsFacts): Binding {
        if (segment.contains("영업이익률")) {
            return Binding(setOfNotNull(facts.operatingMarginPct?.let(::pctLiteral)), bound = true, growth = false)
        }
        val subject = SUBJECT.findAll(segment).lastOrNull()?.value
        val revenue = subject?.startsWith("매출") == true
        if (segment.contains("증감률")) {
            if (subject == null) return Binding(emptySet(), bound = true, growth = true)
            val period = PERIOD.findAll(prefix).lastOrNull()?.value
            val qoq = if (period != "전년 동기") {
                if (revenue) facts.revenueQoqPct else facts.operatingProfitQoqPct
            } else {
                null
            }
            val yoy = if (period != "직전 분기") {
                if (revenue) facts.revenueYoyPct else facts.operatingProfitYoyPct
            } else {
                null
            }
            return Binding(listOfNotNull(qoq, yoy).map(::pctLiteral).toSet(), bound = true, growth = true)
        }
        if (subject != null) {
            val amount = if (revenue) facts.revenueKrw.toString() else facts.operatingProfitKrw.toString()
            return Binding(setOf(amount), bound = true, growth = false)
        }
        return Binding(setOfNotNull(facts.bsnsYear.toString(), facts.receiptNo), bound = false, growth = false)
    }

    private fun pctLiteral(value: BigDecimal): String = formatPct(value).removeSuffix("%")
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
