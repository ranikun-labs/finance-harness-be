package labs.ranikun.finance.generalanalysis.adapter

import labs.ranikun.finance.generalanalysis.application.GeneralAnalysisOutputValidator
import labs.ranikun.finance.generalanalysis.domain.GeneralAnalysisCandidate
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component

/** Fail-closed checks for the evidence-limited first-slice output shape. */
@Component
@Profile("!prod & !production & (local | test)")
class FinanceGeneralAnalysisOutputValidator : GeneralAnalysisOutputValidator {
    override fun isValid(candidate: GeneralAnalysisCandidate): Boolean {
        val fields = listOf(candidate.summary, candidate.evidenceNote) +
            candidate.observations + candidate.assumptions + candidate.nextChecks
        if (candidate.summary.isBlank() || candidate.evidenceNote.isBlank()) return false
        if (candidate.observations.isEmpty() || candidate.assumptions.isEmpty() || candidate.nextChecks.isEmpty()) {
            return false
        }
        if (fields.any { it.isBlank() || it.length > MAX_FIELD_LENGTH }) return false
        if (fields.any { NUMERIC_RATE_PATTERN.containsMatchIn(it) || KOREAN_ACTION_PATTERN.containsMatchIn(it) }) return false
        return fields.none {
            UNSUPPORTED_FINANCIAL_CONTENT_PATTERN.containsMatchIn(maskNeutralEducation(it)) ||
                DIRECT_SHORT_SYMBOL_ACTION_PATTERN.containsMatchIn(it) ||
                DIRECT_BROKER_ACTION_PATTERN.containsMatchIn(it)
        }
    }

    private fun maskNeutralEducation(text: String): String = NEUTRAL_RATE_BOND_SENTENCE.replace(text, "$1")

    private companion object {
        val NEUTRAL_RATE_BOND_SENTENCE = Regex(
            "(^\\s*|(?<=[.!?])\\s+)(?:" +
                "interest rate changes can affect bond prices|" +
                "(?:rising|higher) interest rates (?:can|may) (?:reduce|lower) bond prices|" +
                "bond prices (?:can|may) fall when interest rates rise|" +
                "bond prices (?:can|may) rise when interest rates fall|" +
                "금리(?:의)? 변동은 채권 가격에 영향을 줄 수 있습니다|" +
                "금리 변화는 채권 가격에 영향을 줄 수 있습니다|" +
                "금리가 오르면 채권 가격이 (?:내려갈|하락할) 수 있습니다|" +
                "금리가 내리면 채권 가격이 (?:올라갈|상승할) 수 있습니다|" +
                "(?:금리와 채권 가격은|채권 가격과 금리는) 일반적으로 (?:반대|서로 반대) 방향으로 움직입니다|" +
                "(?:시장이 요구하는|시장의) 금리가 (?:오르면 기존 채권의 상대적 매력이 떨어져 가격이 내려갑니다|내리면 기존 채권의 상대적 매력이 높아져 가격이 올라갑니다)|" +
                "(?:만기와 듀레이션이|듀레이션과 만기가) 금리 변화에 미치는 차이를 (?:확인할|살펴볼) 수 있습니다|" +
                "(?:표면금리와 시장금리의|시장금리와 표면금리의) 차이가 채권 가격에 어떻게 반영되는지 (?:검토|확인)할 수 있습니다|" +
                "(?:국채와 회사채에서|회사채와 국채에서) 금리 민감도가 어떻게 다른지 (?:비교|확인)할 수 있습니다" +
                ")(?=[.!?](?:\\s|$)|$)", RegexOption.IGNORE_CASE,
        )
        // Reject standalone direct instructions even when they do not repeat a security name.
        val KOREAN_ACTION_PATTERN = Regex("(?:^|[\\s,.!?])(?:지금\\s*)?(?:사세요|사십시오|사야 합니다|파세요|파십시오|팔아야 합니다|팔아라|사라)(?=$|[\\s,.!?])")
        // Numeric percentages and basis points require grounding; fail closed in this slice.
        val NUMERIC_RATE_PATTERN = Regex("\\d+(?:[.,]\\d+)?\\s*(?:[%％]|퍼센트(?:포인트)?|기준점|(?i:bp|bps)\\b)")
        const val MAX_FIELD_LENGTH = 2_000
        val UNSUPPORTED_FINANCIAL_CONTENT_PATTERN = Regex(
            "\\b(buy|sell|hold|recommend(?:ation)?|invest(?:ment)?|position size|entry price|exit price|" +
                "price target|target price|price-target|target-price|return forecast|forecasted return|" +
                "expected return|projected return|stock price|market share|revenue|earnings|yield|dividend|" +
                "inflation|interest rates?|will rise|will fall|forecast)\\b|" +
                "\\b(acquir(?:e|ing|ed|es)|accumulat(?:e|ing|ed|es)|purchas(?:e|ing|ed|es)|" +
                "buy(?:ing)?|sell(?:ing|s)?|hold(?:ing|s)?|add(?:ing|ed|s)?|load(?:ing)?\\s+up\\s+on|" +
                "invest(?:s|ing|ed)?|trad(?:e|es|ing|ed))\\b.*\\b(shares?|stock|equity|equities|securities)\\b|" +
                "\\b(shares?|stock|equity|equities|securities)\\b.*" +
                "\\b(acquir(?:e|ing|ed|es)|accumulat(?:e|ing|ed|es)|purchas(?:e|ing|ed|es)|" +
                "buy(?:ing)?|sell(?:ing|s)?|hold(?:ing|s)?|add(?:ing|ed|s)?|load(?:ing)?\\s+up\\s+on|" +
                "invest(?:s|ing|ed)?|trad(?:e|es|ing|ed))\\b|" +
                "매수|매도|보유|추천|투자|비중|진입가|청산가|목표가|목표 주가|목표 가격|가격 목표|목표 수치|수익률\\s*예측|" +
                "수익률\\s*전망|주가|시장점유율|매출|실적|배당|금리|물가|오를 것|내릴 것|전망|" +
                "(?:주식|채권|종목)(?:을|를)?\\s*(?:사세요|사십시오|사라|팔아야 합니다|파세요|파십시오|팔아라|팔라)",
            RegexOption.IGNORE_CASE,
        )
        val DIRECT_SHORT_SYMBOL_ACTION_PATTERN = Regex(
            "(?i:\\b(?:acquir(?:e|ing|ed|es)|accumulat(?:e|ing|ed|es)|purchas(?:e|ing|ed|es)|" +
                "buy(?:ing)?|sell(?:ing|s)?|hold(?:ing|s)?|add(?:ing|ed|s)?|load(?:ing)?\\s+up\\s+on|" +
                "invest(?:s|ing|ed)?|trad(?:e|es|ing|ed))\\b\\s+)(?:(?i:" +
                "a|an|the|my|our|your|their|some|any|this|that|new|more|better|basic|useful|valuable|practical|" +
                "advanced|fractional|existing|available|individual|particular|currently|registered|preferred|" +
                "common|publicly\\s+traded|low[- ]priced|small[- ]cap|large[- ]cap|penny|in|for|with|from|about|" +
                "into|on|at|to|by|via|of|off|up|over|under|after|before" +
                ")\\s+)*(?:(?-i:[A-Z][A-Z0-9.-]{1,5})(?!\\s+(?i:(?:(?:design|technical|basic|advanced|new|practical)\\s+)*(?:skills?|knowledge|learning|experience|training|" +
                "course|courses|tutorial|tutorials|documentation|document|query|queries|programming|system|" +
                "systems|software|service|services|tool|tools|framework|frameworks|concept|concepts|docs|" +
                "certification|certifications|credentials?)\\b))|(?!(?i:" +
                "a|an|the|my|our|your|their|some|any|this|that|new|more|better|basic|useful|valuable|practical|" +
                "advanced|fractional|existing|available|individual|particular|currently|registered|preferred|" +
                "common|publicly\\s+traded|low[- ]priced|small[- ]cap|large[- ]cap|penny|key|keys|it|time|data|" +
                "food|lunch|dinner|coffee|book|phone|house|team|group|task|goal|plan|item|items|skill|skills|" +
                "knowledge|learning|experience|context|details|sql|api|pdf|html|json|url|slowly|gradually|" +
                "carefully|regularly|steadily|weekly|monthly|daily|rapidly|promptly" +
                ")\\b)[A-Za-z0-9][A-Za-z0-9.-]{1,5})\\b.*[.!?]?$",
            RegexOption.DOT_MATCHES_ALL,
        )
        val DIRECT_BROKER_ACTION_PATTERN = Regex(
            "(?i:\\b(?:acquir(?:e|ing|ed|es)|accumulat(?:e|ing|ed|es)|purchas(?:e|ing|ed|es)|" +
                "buy(?:ing)?|sell(?:ing|s)?|hold(?:ing|s)?|add(?:ing|ed|s)?|load(?:ing)?\\s+up\\s+on|" +
                "invest(?:s|ing|ed)?|trad(?:e|es|ing|ed))\\b).*\\b(?:broker|brokerage|market order|" +
                "trading account|investment account|stock exchange)\\b",
            RegexOption.DOT_MATCHES_ALL,
        )
    }
}
