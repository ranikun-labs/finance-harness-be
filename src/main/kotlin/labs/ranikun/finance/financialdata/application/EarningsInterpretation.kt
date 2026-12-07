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

    /** 숫자·부호·항목·단위 중 하나라도 사실 필드와 맞지 않아 버림(계약 문서: 숫자·부호·항목·단위 불일치). */
    OMITTED_NUMERIC_MISMATCH,

    /** 매수·매도 권유, 투자·전망 표현 등 정책 위반 표현이 있어 버림. */
    OMITTED_POLICY_VIOLATION,
}

/**
 * 해석 문장 검증기(fail-closed). 판단이 애매하면 버린다. 문장은 "계산 결과를 풀어 쓴 것"만 허용한다.
 * - 정책: 투자 권유·전망 표현은 숫자 검사보다 먼저 본다(FinanceAdvicePhrases 공통 어휘).
 * - 숫자 대상: 사실 필드(매출·영업이익·영업이익률·증감률·회계연도·접수번호)에서 만든 정확한 표기만 허용한다.
 *   render() 전체 텍스트는 허용 근거로 쓰지 않는다.
 * - 항목: 항목명은 단어 경계와 조사까지 본다. 숫자 앞 구간에 사실 필드에 없는 재무 항목(매출총이익·매출원가 등)이 있으면 버린다.
 * - 기간: 숫자 앞·뒤 문맥의 기간어(직전 분기 / 전년 동기)를 대조한다. 기간을 특정할 수 없으면 두 기간 값이 같을 때만 허용한다.
 * - 단위: 금액은 "원", 비율·증감률은 "%", 회계연도는 "년"일 때만 허용한다. 접수번호는 뒤에 단위가 없을 때만 허용한다.
 * - 부호: 표기 그대로 비교한다. "-5.00%"를 "5.00%"로 바꾸면 버린다.
 * - 방향: 증가·감소 계열 표현이 있는 문장은 같은 문장에 증감률 숫자가 있고 부호가 맞을 때만 통과한다.
 *   증감률 숫자가 없거나 금액만 있는 문장의 방향 표현은 버린다.
 * - 표기 방어: ASCII가 아닌 숫자(전각 등), 유니코드 마이너스·△·▲, 한글 수사 금액("백만원")은 검사 전에 거부한다.
 *
 * 숨은 한계: 규칙 기반 문장 분해는 문장 구조를 완전히 이해하지 못한다. 한 문장에 상반된 방향 표현이 섞이거나
 * 기간·항목 문맥이 모호하면 보수적으로 버린다. 어휘 목록 방식은 목록에 없는 표현을 놓칠 수 있다.
 * 근본 보장은 자리표시자 방식(모델은 문장 틀만, 숫자·항목·단위는 코드가 채움)에서만 가능하다(2단계 진입 조건).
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

    private const val ITEM_END = "(?=[은는이가을를의과와도,\\s(]|\\z)"
    private val SUBJECT = Regex("영업이익률|영업이익$ITEM_END|매출액$ITEM_END|매출$ITEM_END")

    /** 사실 필드에 없는 재무 항목. 항목 토큰을 걷어낸 뒤에도 남으면 버린다. */
    private val UNKNOWN_ITEM = Regex("이익|원가|채권|비용|자산|부채|자본|현금|잉여금|수익|손실|매출")
    private val PERIOD = Regex("직전 분기|전년 동기")

    private val UP_WORDS = setOf("증가", "상승", "늘", "급증", "확대", "성장", "개선", "반등")
    private val DOWN_WORDS = setOf("역성장", "감소", "하락", "줄", "급감", "축소", "악화", "둔화", "후퇴", "뒷걸음")
    private val DIRECTION = Regex((UP_WORDS + DOWN_WORDS).sortedByDescending { it.length }.joinToString("|"))

    private enum class Kind { AMOUNT, RATE, YEAR, RECEIPT }

    private enum class Sign { POSITIVE, ZERO, NEGATIVE }

    private class Binding(val allowed: Map<String, Kind>, val growth: Boolean)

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
        val growthSigns = mutableListOf<Sign>()
        var segmentStart = 0
        for (match in NUMBER_TOKEN.findAll(sentence)) {
            val start = match.range.first
            val end = match.range.last + 1
            val segment = sentence.substring(segmentStart, start)
            segmentStart = end
            if (UNKNOWN_ITEM.containsMatchIn(segment.replace(SUBJECT, " "))) return false
            val prefix = sentence.substring(0, start)
            val rest = sentence.substring(end)
            val nextNumber = NUMBER_TOKEN.find(rest)?.range?.first ?: rest.length
            val comma = rest.indexOf(',').let { if (it < 0) rest.length else it }
            val suffix = rest.substring(0, minOf(nextNumber, comma))
            val binding = bind(segment, prefix, suffix, facts) ?: return false
            val literal = (if (match.groupValues[1] == "-") "-" else "") +
                match.groupValues[2].replace(",", "") + match.groupValues[3]
            val kind = binding.allowed[literal] ?: return false
            if (!unitMatches(kind, rest)) return false
            if (binding.growth) growthSigns += signOf(literal)
        }
        return directionMatches(sentence, growthSigns)
    }

    /** 숫자 앞 구간(segment)과 앞·뒤 기간어로 허용 표기를 정한다. 모순되거나 문맥이 없으면 null(버림). */
    private fun bind(segment: String, prefix: String, suffix: String, facts: EarningsFacts): Binding? {
        if (segment.contains("영업이익률")) {
            val margin = facts.operatingMarginPct?.let(::pctLiteral)
            return Binding(margin?.let { mapOf(it to Kind.RATE) } ?: emptyMap(), growth = false)
        }
        val subject = SUBJECT.findAll(segment).lastOrNull()?.value
        if (segment.contains("증감률")) {
            if (subject == null) return null
            val revenue = subject.startsWith("매출")
            val prefixPeriod = PERIOD.findAll(prefix).lastOrNull()?.value
            val suffixPeriod = PERIOD.find(suffix)?.value
            if (prefixPeriod != null && suffixPeriod != null && prefixPeriod != suffixPeriod) return null
            val period = prefixPeriod ?: suffixPeriod
            val qoq = (if (revenue) facts.revenueQoqPct else facts.operatingProfitQoqPct)?.let(::pctLiteral)
            val yoy = (if (revenue) facts.revenueYoyPct else facts.operatingProfitYoyPct)?.let(::pctLiteral)
            val allowed: Set<String> = when (period) {
                "직전 분기" -> setOfNotNull(qoq)
                "전년 동기" -> setOfNotNull(yoy)
                else -> if (qoq != null && qoq == yoy) setOf(qoq) else emptySet()
            }
            return Binding(allowed.associateWith { Kind.RATE }, growth = true)
        }
        if (subject != null) {
            val amount = if (subject.startsWith("매출")) facts.revenueKrw else facts.operatingProfitKrw
            return Binding(mapOf(amount.toString() to Kind.AMOUNT), growth = false)
        }
        val generic = mutableMapOf(facts.bsnsYear.toString() to Kind.YEAR)
        facts.receiptNo?.let { generic[it] = Kind.RECEIPT }
        return Binding(generic, growth = false)
    }

    private fun unitMatches(kind: Kind, rest: String): Boolean = when (kind) {
        Kind.AMOUNT -> rest.startsWith("원")
        Kind.RATE -> rest.startsWith("%")
        Kind.YEAR -> rest.startsWith("년")
        Kind.RECEIPT -> rest.isEmpty() || rest[0] in " ),.;:\n"
    }

    private fun directionMatches(sentence: String, growthSigns: List<Sign>): Boolean {
        val words = DIRECTION.findAll(sentence).map { it.value }.toList()
        if (words.isEmpty()) return true
        val up = words.any { it in UP_WORDS }
        val down = words.any { it in DOWN_WORDS }
        if (up && down) return false
        if (growthSigns.isEmpty()) return false
        return if (up) growthSigns.all { it == Sign.POSITIVE } else growthSigns.all { it == Sign.NEGATIVE }
    }

    private fun signOf(literal: String): Sign = when {
        literal.startsWith("-") -> Sign.NEGATIVE
        literal.any { it in '1'..'9' } -> Sign.POSITIVE
        else -> Sign.ZERO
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
