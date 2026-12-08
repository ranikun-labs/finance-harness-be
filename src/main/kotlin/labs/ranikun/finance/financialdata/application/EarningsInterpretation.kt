package labs.ranikun.finance.financialdata.application

import labs.ranikun.finance.financialdata.domain.DartComparisonStatus
import labs.ranikun.finance.financialdata.domain.DartComparisonStatuses
import labs.ranikun.finance.financialdata.domain.DartFiscalQuarter
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.DartValueScope
import labs.ranikun.finance.financialdata.domain.FsBasis
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * 해석 문장 입력. DartEarningsTool이 코드로 계산한 값과 출처, 비교 상태만 담는다.
 * 원문 공시 전체·API 키·요청 URL은 담지 않는다.
 */
data class EarningsFacts(
    val stockCode: String,
    val bsnsYear: Int,
    val period: DartReportPeriod,
    val basis: FsBasis,
    /** 값이 덮는 기간(DART 가이드: 분/반기 IS는 3개월, 사업보고서는 12개월). 기간 표기의 근거다. */
    val valueScope: DartValueScope,
    /** 회계 분기(Q1·Q2·Q3). 연간 값이면 null. */
    val fiscalQuarter: DartFiscalQuarter?,
    val revenueKrw: Long,
    val operatingProfitKrw: Long,
    /** 직전 분기 영업이익 원값. 계약 2.2절 판정의 부호 입력이다(증감률 계산에는 쓰지 않는다). */
    val previousQuarterOperatingProfitKrw: Long?,
    /** 전년 동기 영업이익 원값. 계약 2.2절 판정의 부호 입력이다. */
    val priorYearOperatingProfitKrw: Long?,
    val operatingMarginPct: BigDecimal?,
    val revenueQoqPct: BigDecimal?,
    val operatingProfitQoqPct: BigDecimal?,
    val revenueYoyPct: BigDecimal?,
    val operatingProfitYoyPct: BigDecimal?,
    val receiptNo: String?,
    val originalUrl: String?,
    /** 비교 상태(계약 8.1절). UNKNOWN 문장(2.3절)을 정하는 데만 쓴다. null이면 UNKNOWN 문장을 만들지 않는다. */
    val comparisons: DartComparisonStatuses? = null,
) {
    /**
     * 보고서 기간 표기. 사실 값(valueScope·fiscalQuarter)에서 만든다.
     * 보고서 종류(period)와 사실 값이 모순되면 null이라 해석 전체를 생략한다.
     */
    fun periodLabel(): String? {
        if (valueScope != period.valueScope || fiscalQuarter != period.fiscalQuarter) return null
        return when (valueScope) {
            DartValueScope.ANNUAL_12M -> if (fiscalQuarter == null) "사업연도(12개월)" else null
            DartValueScope.QUARTER_3M -> when (fiscalQuarter) {
                DartFiscalQuarter.Q1 -> "1분기"
                DartFiscalQuarter.Q2 -> "2분기(3개월)"
                DartFiscalQuarter.Q3 -> "3분기(3개월)"
                null -> null
            }
        }
    }

    /** 해석 문장 맨 앞의 기간 머리문장. 기간 표기가 없으면 null이고, 그때 해석 전체를 생략한다(fail-closed). */
    fun periodHeading(): String? = periodLabel()?.let { "${bsnsYear}년 $it 기준입니다." }
}

/**
 * 틀 ID 선택 포트. 현재 기본 구현은 코드가 만든 틀 목록을 그대로 돌려주는 결정적 구현이며 모델을 호출하지 않는다(계약 2절 결정 G).
 * 모델을 다시 켜면 틀 ID 목록만 받는다. null은 응답 없음(UNAVAILABLE). 구현체는 EarningsFacts만 받는다.
 */
fun interface EarningsInterpretationPort {
    fun selectTemplates(facts: EarningsFacts): List<String>?
}

enum class EarningsInterpretationStatus {
    /** 코드가 만든 문장(sections)과 그 연결문(text)이 응답에 포함됨. */
    GENERATED,

    /** 해석 대상이 아님(수치 불완전·데이터 소스 미설정·비정상 조회 상태 등). 문장 없음. */
    SKIPPED,

    /** 문장 생성기 예외 또는 모델 응답 없음(null). 문장 없음. 수치는 그대로 나간다. */
    UNAVAILABLE,

    /**
     * 사실 값과 맞지 않아 문장을 만들 수 없음: 분석 문장(금액·이익률·증감·판정)이 하나도 없거나,
     * 보고서 기간 표기가 보고서 종류와 모순되어 기간 머리문장을 만들 수 없음.
     */
    OMITTED_NUMERIC_MISMATCH,

    /** 틀 ID가 허용 목록 밖이거나 중복·빈 목록. 정상 코드 경로에서는 나지 않는다(방어용). */
    OMITTED_POLICY_VIOLATION,
}

/** 해석 문장의 구분(계약 2.1절). FACT=사실, INTERPRETATION=판정 문장, UNKNOWN=알 수 없음. */
enum class InterpretationKind {
    FACT,
    INTERPRETATION,
    UNKNOWN,
}

/** 해석 문장 한 개. templateId는 계약 2.1·2.2·2.3절의 틀 ID다. */
data class InterpretationSection(
    val kind: InterpretationKind,
    val templateId: String,
    val text: String,
)

/**
 * 사실 문장 틀(FACT). 금액·이익률·증감률·출처를 사실 값으로 만든다.
 * 방향어는 증감률 표시값의 부호로만 정하며, 값은 절댓값으로 쓴다.
 * 흑자·적자 판정은 여기 없다. INTERPRETATION 틀(계약 2.2절)이 맡는다.
 * 열거 순서가 응답 문장의 출력 순서다(계약 2.1절).
 */
enum class EarningsSentenceTemplate(private val builder: (EarningsFacts) -> String?) {
    REVENUE_AMOUNT({ f -> "매출액은 ${formatKrw(f.revenueKrw)}입니다." }),
    OPERATING_PROFIT_AMOUNT({ f -> "영업이익은 ${formatKrw(f.operatingProfitKrw)}입니다." }),
    OPERATING_MARGIN({ f -> f.operatingMarginPct?.let { "영업이익률은 ${formatPct(it)}입니다." } }),
    REVENUE_QOQ({ f -> if (!qoqApplicable(f)) null else f.revenueQoqPct?.let { growthSentence("직전 분기 대비 매출액", it) } }),
    OPERATING_PROFIT_QOQ({ f -> if (!qoqApplicable(f)) null else f.operatingProfitQoqPct?.let { growthSentence("직전 분기 대비 영업이익", it) } }),
    REVENUE_YOY({ f -> f.revenueYoyPct?.let { growthSentence("${yoyBase(f)} 매출액", it) } }),
    OPERATING_PROFIT_YOY({ f -> f.operatingProfitYoyPct?.let { growthSentence("${yoyBase(f)} 영업이익", it) } }),
    SOURCE_RECEIPT({ f -> f.receiptNo?.let { "출처는 DART 정기보고서(접수번호 $it)입니다." } }),
    ;

    /** 사실 값이 없으면 null(문장 생략). */
    fun render(facts: EarningsFacts): String? = builder(facts)

    private companion object {
        fun growthSentence(subject: String, value: BigDecimal): String = when (value.signum()) {
            0 -> "${subject} 증감률은 ${formatPct(value)}입니다."
            1 -> "${subject}은 ${formatPct(value)} 증가했습니다."
            else -> "${subject}은 ${formatPct(value.abs())} 감소했습니다."
        }
    }
}

/** 직전 분기 비교는 분기 값에서만 쓴다. 연간 원자료에는 직전 분기가 없으므로 QoQ 문장·판정은 연간에서 없다(방어). */
private fun qoqApplicable(facts: EarningsFacts): Boolean = facts.valueScope != DartValueScope.ANNUAL_12M

/** 연간 값은 "전년 대비", 분기 값은 "전년 동기 대비"로 쓴다. */
private fun yoyBase(facts: EarningsFacts): String =
    if (facts.valueScope == DartValueScope.ANNUAL_12M) "전년 대비" else "전년 동기 대비"

/** 코드 고정 판정·알 수 없음 문장의 틀 ID(계약 2.2·2.3절). 모델은 이 틀을 고르지 않는다. */
private object JudgementTemplateIds {
    const val PERIOD_HEADING = "PERIOD_HEADING"
    const val TURN_TO_LOSS = "INTERP_TURN_TO_LOSS"
    const val TURN_TO_PROFIT = "INTERP_TURN_TO_PROFIT"
    const val LOSS_CONTINUES = "INTERP_LOSS_CONTINUES"
    const val BOTH_UP = "INTERP_BOTH_UP"
    const val BOTH_DOWN = "INTERP_BOTH_DOWN"
    const val REVENUE_UP_PROFIT_DOWN = "INTERP_REVENUE_UP_PROFIT_DOWN"
    const val REVENUE_DOWN_PROFIT_UP = "INTERP_REVENUE_DOWN_PROFIT_UP"
    const val NO_CHANGE = "INTERP_NO_CHANGE"
    const val UNKNOWN_LIMIT = "UNKNOWN_COMPARISON_LIMIT"
    const val UNKNOWN_TIME = "UNKNOWN_COMPARISON_TIME"
    const val UNKNOWN_FAILED = "UNKNOWN_COMPARISON_FAILED"
}

/**
 * 해석 문장 조립기. 모든 문장을 코드가 만든다(계약 2절 결정 G).
 * 입력 선택(selected)은 FACT 틀 목록에만 적용되고, 증감·출처 틀과 판정·알 수 없음 문장은 항상 넣는다.
 */
internal object EarningsSentenceComposer {
    /** 모델 선택과 무관하게 항상 넣는 FACT 틀: 두 기준의 증감률과 출처(Owner 결정, RPL-327). 사실 값이 없으면 render가 null이라 빠진다. */
    private val ALWAYS_TEMPLATES: Set<EarningsSentenceTemplate> = setOf(
        EarningsSentenceTemplate.SOURCE_RECEIPT,
        EarningsSentenceTemplate.REVENUE_QOQ,
        EarningsSentenceTemplate.OPERATING_PROFIT_QOQ,
        EarningsSentenceTemplate.REVENUE_YOY,
        EarningsSentenceTemplate.OPERATING_PROFIT_YOY,
    )

    fun compose(selected: List<String>?, facts: EarningsFacts): EarningsInterpretation {
        if (selected == null) return EarningsInterpretation(EarningsInterpretationStatus.UNAVAILABLE, null)
        if (selected.isEmpty() || selected.toSet().size != selected.size) {
            return EarningsInterpretation(EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION, null)
        }
        val chosen = selected.map { id ->
            EarningsSentenceTemplate.entries.firstOrNull { it.name == id }
                ?: return EarningsInterpretation(EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION, null)
        }.toMutableSet()
        chosen.addAll(ALWAYS_TEMPLATES)
        // FACT 출력 순서는 틀 정의 순서로 고정한다. 모델이 고른 순서는 쓰지 않는다. 출처는 FACT의 마지막 항목이다.
        val factSections = EarningsSentenceTemplate.entries
            .filter { it in chosen }
            .mapNotNull { t -> t.render(facts)?.let { InterpretationSection(InterpretationKind.FACT, t.name, it) } }
        val interpretations = listOfNotNull(
            judgeQoq(facts),
            judgeYoy(facts),
        )
        val unknowns = listOfNotNull(
            unknownQoq(facts),
            unknownYoy(facts),
        )
        // 금액·이익률·증감·판정 문장이 하나도 없으면 출처만 남으므로 전체를 생략한다(계약 2.5절, RPL-327 규칙 8).
        val hasAnalysis = factSections.any { it.templateId != EarningsSentenceTemplate.SOURCE_RECEIPT.name } ||
            interpretations.isNotEmpty()
        if (!hasAnalysis) return EarningsInterpretation(EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH, null)
        // 기간 머리문장은 항상 맨 앞이다. 기간을 알 수 없으면 해석 전체를 생략한다.
        val heading = facts.periodHeading()
            ?: return EarningsInterpretation(EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH, null)
        val sections = listOf(InterpretationSection(InterpretationKind.FACT, JudgementTemplateIds.PERIOD_HEADING, heading)) +
            factSections + interpretations + unknowns
        return EarningsInterpretation(
            EarningsInterpretationStatus.GENERATED,
            sections.joinToString(" ") { it.text },
            sections,
        )
    }

    private fun judgeQoq(facts: EarningsFacts): InterpretationSection? {
        if (!qoqApplicable(facts)) return null
        return judgeBasis("직전 분기 대비", facts.previousQuarterOperatingProfitKrw, facts.operatingProfitKrw, facts.revenueQoqPct, facts.operatingProfitQoqPct)
    }

    private fun judgeYoy(facts: EarningsFacts): InterpretationSection? =
        judgeBasis(yoyBase(facts), facts.priorYearOperatingProfitKrw, facts.operatingProfitKrw, facts.revenueYoyPct, facts.operatingProfitYoyPct)

    /**
     * 기준 하나의 판정(계약 2.2절). 첫 번째로 맞는 조건 하나만 쓴다.
     * 전환·지속은 영업이익 부호로 정하고, 기준 영업이익이 null이면 판정하지 않는다(0으로 보지 않는다).
     * 증감 판정은 표시값(소수 둘째 자리) 부호로 정한다.
     */
    private fun judgeBasis(
        label: String,
        baseOperatingProfitKrw: Long?,
        currentOperatingProfitKrw: Long,
        revenuePct: BigDecimal?,
        operatingProfitPct: BigDecimal?,
    ): InterpretationSection? {
        fun section(id: String, text: String) = InterpretationSection(InterpretationKind.INTERPRETATION, id, text)
        if (baseOperatingProfitKrw != null) {
            if (baseOperatingProfitKrw > 0L && currentOperatingProfitKrw < 0L) {
                return section(JudgementTemplateIds.TURN_TO_LOSS, "$label 영업이익은 흑자에서 적자로 전환했습니다.")
            }
            if (baseOperatingProfitKrw < 0L && currentOperatingProfitKrw > 0L) {
                return section(JudgementTemplateIds.TURN_TO_PROFIT, "$label 영업이익은 적자에서 흑자로 전환했습니다.")
            }
            if (baseOperatingProfitKrw < 0L && currentOperatingProfitKrw < 0L) {
                return section(JudgementTemplateIds.LOSS_CONTINUES, "$label 영업이익은 적자가 이어졌습니다.")
            }
        }
        // 방향 입력이 null이면 판정하지 않는다(기준 매출 0 이하, 기준 영업이익 0 이하 또는 이번 영업이익 음수 등).
        if (revenuePct == null || operatingProfitPct == null) return null
        val revenueSign = revenuePct.signum()
        val profitSign = operatingProfitPct.signum()
        return when {
            revenueSign == 0 && profitSign == 0 ->
                section(JudgementTemplateIds.NO_CHANGE, "$label 매출액과 영업이익의 증감률은 모두 0.00%입니다.")
            revenueSign == 0 || profitSign == 0 -> null
            revenueSign > 0 && profitSign > 0 ->
                section(JudgementTemplateIds.BOTH_UP, "$label 매출액과 영업이익이 모두 증가했습니다.")
            revenueSign < 0 && profitSign < 0 ->
                section(JudgementTemplateIds.BOTH_DOWN, "$label 매출액과 영업이익이 모두 감소했습니다.")
            revenueSign > 0 ->
                section(JudgementTemplateIds.REVENUE_UP_PROFIT_DOWN, "$label 매출액은 증가했지만 영업이익은 감소했습니다.")
            else ->
                section(JudgementTemplateIds.REVENUE_DOWN_PROFIT_UP, "$label 매출액은 감소했지만 영업이익은 증가했습니다.")
        }
    }

    private fun unknownQoq(facts: EarningsFacts): InterpretationSection? {
        if (!qoqApplicable(facts)) return null
        return unknownSection("직전 분기 대비", facts.comparisons?.previousQuarter)
    }

    private fun unknownYoy(facts: EarningsFacts): InterpretationSection? =
        unknownSection(yoyBase(facts), facts.comparisons?.priorYear)

    /** 비교가 건너뛰어졌거나 실패한 경우만 알 수 없음 문장을 만든다(계약 2.3절). COMPUTED·NOT_APPLICABLE은 문장이 없다. */
    private fun unknownSection(label: String, status: DartComparisonStatus?): InterpretationSection? {
        fun section(id: String, text: String) = InterpretationSection(InterpretationKind.UNKNOWN, id, text)
        return when (status) {
            DartComparisonStatus.SKIPPED_LIMIT_EXCEEDED ->
                section(JudgementTemplateIds.UNKNOWN_LIMIT, "$label 비교는 DART 일일 조회 한도 때문에 조회하지 않아 알 수 없습니다.")
            DartComparisonStatus.SKIPPED_TIME_BUDGET ->
                section(JudgementTemplateIds.UNKNOWN_TIME, "$label 비교는 응답 시간 제한 때문에 조회하지 않아 알 수 없습니다.")
            DartComparisonStatus.FAILED ->
                section(JudgementTemplateIds.UNKNOWN_FAILED, "$label 비교는 공시 자료를 가져오지 못해 알 수 없습니다.")
            DartComparisonStatus.COMPUTED, DartComparisonStatus.NOT_APPLICABLE, null -> null
        }
    }
}

/** 한 자리 소수가 아닌 고정 2자리 표기. 해석 문장과 입력 텍스트가 같은 표기를 쓰게 한다. */
internal fun formatPct(value: BigDecimal): String =
    value.setScale(2, RoundingMode.HALF_UP).toPlainString() + "%"

internal fun formatKrw(value: Long): String = String.format(Locale.ROOT, "%,d", value) + "원"
