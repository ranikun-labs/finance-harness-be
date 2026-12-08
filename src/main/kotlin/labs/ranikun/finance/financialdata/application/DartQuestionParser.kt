package labs.ranikun.finance.financialdata.application

import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.FsBasis
import java.text.Normalizer
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId

/** 해석 실패 시 FE가 직접 입력 화면으로 안내하는 경로(계약 v2 3절, 제안 필드). */
data class DartQuestionGuide(val route: String = "/app/analysis")

/** 해석 실패 이유 코드. 사용자에게는 쉬운 말로 풀어 보여주고, 코드는 기계 판독용이다. */
enum class DartQuestionUnresolvedReason {
    QUESTION_TOO_LONG,
    NO_COMPANY,
    AMBIGUOUS_COMPANY,
    NO_YEAR,
    AMBIGUOUS_YEAR,
    UNSUPPORTED_YEAR,
    NO_PERIOD,
    AMBIGUOUS_PERIOD,
    UNSUPPORTED_PERIOD,
    HALF_YEAR_UNDEFINED,
    AMBIGUOUS_BASIS,
}

sealed interface DartQuestionParseResult {
    /** 요청 4개(종목코드·회계연도·기간·구분)로 확정. 이후 흐름은 기존 조회와 같다. */
    data class Resolved(
        val stockCode: String,
        val corpName: String,
        val bsnsYear: Int,
        val period: DartReportPeriod,
        val basis: FsBasis,
    ) : DartQuestionParseResult

    data class Unresolved(
        val reason: DartQuestionUnresolvedReason,
        val guide: DartQuestionGuide = DartQuestionGuide(),
    ) : DartQuestionParseResult {
        val status: String = STATUS
    }

    companion object {
        const val STATUS = "UNRESOLVED_QUESTION"
    }
}

/**
 * 한국어 질문을 조회 요청으로 바꾸는 결정적 파서(계약 v2 3절). AI와 DART를 호출하지 않는다.
 *
 * 규칙 요약
 * - 회사: 사전의 회사명(정규화 일치, 법인 표기 제거, 끝 조사 의·은·는 등 한 글자 허용) 또는 6자리 종목코드.
 *   후보가 둘 이상이면 모호로 본다. 사전에 없는 6자리 코드가 있으면 추측하지 않고 NO_COMPANY다.
 *   회사명 바로 뒤 토큰이 비회사 어휘(연도·분기·지표어·조사)가 아니면 NO_COMPANY다(계약 3.0절).
 * - 연도: 2024년, 24년, 작년·올해(Asia/Seoul 기준). 둘 이상이면 모호. 2015년부터 기준 연도까지만 허용한다.
 * - 기간: 1·3분기, Q1·1Q·Q3, 2분기(=Q2, 3개월 값, DART 반기보고서 H1), 연간·사업보고서(ANNUAL).
 *   4분기 단독 값은 지원하지 않는다. 상반기는 누적 여부가 계약에 정해지지 않아 해석하지 않는다.
 * - 연결/별도: "별도"가 있으면 별도, 없으면 연결(계약 기본값). 둘 다 있으면 모호.
 */
class DartQuestionParser(
    private val catalog: DartCorpCodeCatalog,
    private val clock: Clock = Clock.system(SEOUL),
) {
    fun parse(question: String): DartQuestionParseResult {
        if (question.length > MAX_QUESTION_LENGTH) return unresolved(DartQuestionUnresolvedReason.QUESTION_TOO_LONG)
        val text = Normalizer.normalize(question, Normalizer.Form.NFKC)
            .let { LEGAL_FORM.replace(it, " ") }

        val company = findStockCodes(text)
        if (company.unknownCode || company.stockCodes.isEmpty()) {
            return unresolved(DartQuestionUnresolvedReason.NO_COMPANY)
        }
        if (company.stockCodes.size > 1) return unresolved(DartQuestionUnresolvedReason.AMBIGUOUS_COMPANY)
        // 회사명 뒤에 모르는 말이 붙으면 더 긴 다른 회사명일 수 있다(예: 카카오 모빌리티). 후보가 있다고 안내하지 않는다.
        if (company.unsafeNameTail) return unresolved(DartQuestionUnresolvedReason.NO_COMPANY)
        val stockCode = company.stockCodes.single()
        val corpName = catalog.findByStockCode(stockCode)?.corpName
            ?: return unresolved(DartQuestionUnresolvedReason.NO_COMPANY)

        val year = when (val step = resolveYear(text)) {
            is Step.Ok -> step.value
            is Step.Fail -> return unresolved(step.reason)
        }
        val period = when (val step = resolvePeriod(text)) {
            is Step.Ok -> step.value
            is Step.Fail -> return unresolved(step.reason)
        }
        val basis = when (val step = resolveBasis(text)) {
            is Step.Ok -> step.value
            is Step.Fail -> return unresolved(step.reason)
        }
        return DartQuestionParseResult.Resolved(stockCode, corpName, year, period, basis)
    }

    private fun unresolved(reason: DartQuestionUnresolvedReason) = DartQuestionParseResult.Unresolved(reason)

    /** unsafeNameTail: 이름으로 걸린 구간 바로 뒤 토큰이 비회사 어휘가 아닌 경우가 있었다. 종목코드 직접 입력에는 없다. */
    private data class CompanyMatch(val stockCodes: Set<String>, val unknownCode: Boolean, val unsafeNameTail: Boolean)

    private fun findStockCodes(text: String): CompanyMatch {
        val codes = linkedSetOf<String>()
        var unknown = false
        STOCK_CODE.findAll(text).forEach { m ->
            if (catalog.findByStockCode(m.value) != null) codes += m.value else unknown = true
        }
        // 종목코드를 직접 쓰면 회사는 그 코드로 정해진다. 뒤 단어로 이름을 다시 판정하지 않는다(계약 3.0절).
        val directCode = codes.isNotEmpty()
        val tokens = text.split(SEPARATOR).filter { it.isNotEmpty() }
        var unsafeTail = false
        for (start in tokens.indices) {
            for (span in 1..MAX_NAME_TOKENS) {
                if (start + span > tokens.size) break
                val head = tokens.subList(start, start + span - 1).joinToString("")
                val next = start + span
                for (last in variantsOf(tokens[start + span - 1])) {
                    val hits = catalog.findByName(head + last)
                    if (hits.isEmpty()) continue
                    hits.forEach { codes += it.stockCode }
                    if (next < tokens.size && !isNonCompanyWord(tokens[next])) unsafeTail = true
                }
            }
        }
        return CompanyMatch(codes, unknown, unsafeTail && !directCode)
    }

    /** 조사를 뗀 형태(실적은→실적)도 비회사 어휘로 본다. */
    private fun isNonCompanyWord(token: String): Boolean = variantsOf(token).any { word ->
        word.first().isDigit() || NON_COMPANY_QUARTER.matches(word) || word in NON_COMPANY_WORDS
    }

    /** 끝 조사 한 글자를 떼어 본 변형. 떼고 남은 말이 사전 이름과 맞을 때만 쓰인다. */
    private fun variantsOf(token: String): List<String> {
        if (token.length >= 3 && token.last() in PARTICLES) return listOf(token, token.dropLast(1))
        return listOf(token)
    }

    private fun resolveYear(text: String): Step<Int> {
        val years = linkedSetOf<Int>()
        FULL_YEAR.findAll(text).forEach { years += it.groupValues[1].toInt() }
        SHORT_YEAR.findAll(text).forEach { years += 2000 + it.groupValues[1].toInt() }
        val today = LocalDate.now(clock).year
        RELATIVE_YEAR.findAll(text).forEach { m ->
            years += today + when (m.value) {
                "재작년" -> -2
                "작년" -> -1
                else -> 0
            }
        }
        return when {
            years.isEmpty() -> Step.Fail(DartQuestionUnresolvedReason.NO_YEAR)
            years.size > 1 -> Step.Fail(DartQuestionUnresolvedReason.AMBIGUOUS_YEAR)
            else -> years.single().let {
                // 상한은 기준 연도다. 미래 연도(예: 30년→2030)는 보고서가 없으므로 거부한다.
                if (it in MIN_BSNS_YEAR..today) Step.Ok(it)
                else Step.Fail(DartQuestionUnresolvedReason.UNSUPPORTED_YEAR)
            }
        }
    }

    private fun resolvePeriod(text: String): Step<DartReportPeriod> {
        if (HALF_YEAR_WORD.containsMatchIn(text)) return Step.Fail(DartQuestionUnresolvedReason.HALF_YEAR_UNDEFINED)
        val quarters = linkedSetOf<Int>()
        // 범위(1~4분기)는 양 끝을 모두 넣어 모호로 만든다. 한쪽만 골라 조용히 바꾸지 않는다.
        QUARTER_RANGE.findAll(text).forEach {
            quarters += it.groupValues[1].toInt()
            quarters += it.groupValues[2].toInt()
        }
        QUARTER_KR.findAll(text).forEach { quarters += it.groupValues[1].toInt() }
        QUARTER_Q.findAll(text).forEach { quarters += it.groupValues[1].toInt() }
        QUARTER_NUM_Q.findAll(text).forEach { quarters += it.groupValues[1].toInt() }

        // null은 지원하지 않는 분기(4분기 단독)다.
        val candidates = quarters.map { PERIOD_BY_QUARTER[it] }.toMutableList()
        if (ANNUAL_WORD.containsMatchIn(text)) candidates += DartReportPeriod.ANNUAL
        if (candidates.isEmpty()) return Step.Fail(DartQuestionUnresolvedReason.NO_PERIOD)
        val distinct = candidates.toSet()
        if (distinct.size > 1) return Step.Fail(DartQuestionUnresolvedReason.AMBIGUOUS_PERIOD)
        val only = distinct.single() ?: return Step.Fail(DartQuestionUnresolvedReason.UNSUPPORTED_PERIOD)
        return Step.Ok(only)
    }

    private fun resolveBasis(text: String): Step<FsBasis> {
        val consolidated = text.contains("연결")
        val separate = text.contains("별도")
        return when {
            consolidated && separate -> Step.Fail(DartQuestionUnresolvedReason.AMBIGUOUS_BASIS)
            separate -> Step.Ok(FsBasis.SEPARATE)
            else -> Step.Ok(FsBasis.CONSOLIDATED)
        }
    }

    private sealed interface Step<out T> {
        data class Ok<T>(val value: T) : Step<T>
        data class Fail(val reason: DartQuestionUnresolvedReason) : Step<Nothing>
    }

    private companion object {
        val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
        const val MAX_QUESTION_LENGTH = 200
        const val MAX_NAME_TOKENS = 4
        const val MIN_BSNS_YEAR = 2015
        const val PARTICLES = "의은는이가을를과와"

        /** 회사명 뒤에 와도 회사명의 일부가 아닌 말(계약 3.0절). 숫자로 시작하는 토큰은 따로 본다. */
        val NON_COMPANY_WORDS = setOf(
            "연간", "사업보고서", "분기", "분기보고서", "반기", "상반기", "하반기", "연결", "별도",
            "실적", "매출", "매출액", "영업이익", "당기순이익", "순이익", "영업손익",
            "작년", "재작년", "올해", "금년", "지난해", "전년", "전년도", "연도", "년도",
            "의", "은", "는", "이", "가", "을", "를", "과", "와", "에", "도", "로", "에서",
        )
        val NON_COMPANY_QUARTER = Regex("(?i)q[1-4]|[1-4]q")

        val LEGAL_FORM = Regex("\\(주\\)|주식회사")
        val SEPARATOR = Regex("[\\s,.?!·/()\\[\\]{}\"'“”‘’:;~]+")
        val STOCK_CODE = Regex("(?<!\\d)\\d{6}(?!\\d)")
        val FULL_YEAR = Regex("(?<!\\d)(20\\d{2})(?!\\d)")
        val SHORT_YEAR = Regex("(?<!\\d)(\\d{2})\\s*년")
        val RELATIVE_YEAR = Regex("재작년|작년|올해|금년")
        val QUARTER_RANGE = Regex("(?<!\\d)([1-4])\\s*[~\\-–]\\s*([1-4])\\s*분기")
        val QUARTER_KR = Regex("(?<!\\d)([1-4])\\s*분기")
        val QUARTER_Q = Regex("(?i)(?<![a-z])Q\\s*([1-4])(?!\\d)")
        val QUARTER_NUM_Q = Regex("(?i)(?<!\\d)([1-4])\\s*Q(?![a-z])")
        val HALF_YEAR_WORD = Regex("상반기|반기")
        val ANNUAL_WORD = Regex("연간|사업보고서")

        val PERIOD_BY_QUARTER: Map<Int, DartReportPeriod> = mapOf(
            1 to DartReportPeriod.Q1,
            2 to DartReportPeriod.H1,
            3 to DartReportPeriod.Q3,
        )
    }
}

/** 파서 결과를 조회 흐름에 넘기는 얇은 서비스. 해석 실패면 조회 함수를 호출하지 않는다(DART·AI 미호출). */
sealed interface DartEarningsQuestionOutcome {
    data class Answered(
        val resolved: DartQuestionParseResult.Resolved,
        val result: DartEarningsQueryResult,
    ) : DartEarningsQuestionOutcome

    data class Unresolved(
        val reason: DartQuestionUnresolvedReason,
        val guide: DartQuestionGuide,
    ) : DartEarningsQuestionOutcome {
        val status: String = DartQuestionParseResult.STATUS
    }
}

class DartEarningsQuestionService(
    private val parser: DartQuestionParser,
    private val query: (DartQuestionParseResult.Resolved) -> DartEarningsQueryResult,
) {
    fun ask(question: String): DartEarningsQuestionOutcome = when (val parsed = parser.parse(question)) {
        is DartQuestionParseResult.Unresolved -> DartEarningsQuestionOutcome.Unresolved(parsed.reason, parsed.guide)
        is DartQuestionParseResult.Resolved -> DartEarningsQuestionOutcome.Answered(parsed, query(parsed))
    }
}
