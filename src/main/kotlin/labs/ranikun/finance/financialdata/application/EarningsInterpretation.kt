package labs.ranikun.finance.financialdata.application

import labs.ranikun.finance.financialdata.domain.DartFiscalQuarter
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.DartValueScope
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
    /** 값이 덮는 기간(DART 가이드: 분/반기 IS는 3개월, 사업보고서는 12개월). 기간 표기의 근거다. */
    val valueScope: DartValueScope,
    /** 회계 분기(Q1·Q2·Q3). 연간 값이면 null. */
    val fiscalQuarter: DartFiscalQuarter?,
    val revenueKrw: Long,
    val operatingProfitKrw: Long,
    /** 직전 분기 영업이익 원값. 흑자·적자 전환 문장의 부호 판정에만 쓴다(증감률 계산에는 쓰지 않는다). */
    val previousQuarterOperatingProfitKrw: Long?,
    /** 전년 동기 영업이익 원값. 흑자·적자 전환 문장의 부호 판정에만 쓴다. */
    val priorYearOperatingProfitKrw: Long?,
    val operatingMarginPct: BigDecimal?,
    val revenueQoqPct: BigDecimal?,
    val operatingProfitQoqPct: BigDecimal?,
    val revenueYoyPct: BigDecimal?,
    val operatingProfitYoyPct: BigDecimal?,
    val receiptNo: String?,
    val originalUrl: String?,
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
 * 해석 선택 포트. 모델은 코드가 정의한 문장 틀 ID 목록만 고른다. 자유 문장을 출력하는 경로가 없다.
 * null은 모델 응답 없음(UNAVAILABLE). 구현체는 EarningsFacts만 받는다.
 */
fun interface EarningsInterpretationPort {
    fun selectTemplates(facts: EarningsFacts): List<String>?
}

enum class EarningsInterpretationStatus {
    /** 선택한 문장 틀로 만든 해석이 응답에 포함됨. */
    GENERATED,

    /** 해석 대상이 아님(수치 불완전·데이터 소스 미설정 등). 문장 없음. */
    SKIPPED,

    /** 모델 호출 실패 또는 응답 없음(null). 문장 없음. */
    UNAVAILABLE,

    /**
     * 사실 값과 맞지 않아 문장을 만들 수 없음: 고른 틀 중 사실 값이 있는 틀이 하나도 없거나,
     * 보고서 기간 표기가 보고서 종류와 모순되어 기간 머리문장을 만들 수 없음.
     */
    OMITTED_NUMERIC_MISMATCH,

    /** 모델 선택이 허용 목록 밖임(알 수 없는 틀 ID, 중복 ID, 빈 목록). */
    OMITTED_POLICY_VIOLATION,
}

/**
 * 코드가 소유한 문장 틀. 모델은 이 ID만 고를 수 있고, 문장의 모든 글자(숫자·단위·기간·방향어)는 여기서 사실 값으로 만든다.
 * 자유 문장이 응답에 들어갈 경로가 없으므로, 틀린 숫자·방향·항목·권유 문장이 구조적으로 나올 수 없다.
 * R1·Delta 반례(V1~V7·N1·S1·A~M)는 모두 모델이 쓴 자유 문장을 전제로 하므로 이 구조에서 성립하지 않는다.
 * 방향어는 증감률의 부호로만 정하며, 값은 절댓값으로 쓴다(방향어가 부호를 대신한다).
 * 기간 머리문장은 이 열거에 없다. 틀이 하나라도 선택되면 EarningsSentenceComposer가 항상 앞에 붙인다.
 * 열거 순서가 응답 문장의 출력 순서다(계약 문서 규칙 3).
 */
enum class EarningsSentenceTemplate(private val builder: (EarningsFacts) -> String?) {
    REVENUE_AMOUNT({ f -> "매출액은 ${formatKrw(f.revenueKrw)}입니다." }),
    OPERATING_PROFIT_AMOUNT({ f -> "영업이익은 ${formatKrw(f.operatingProfitKrw)}입니다." }),
    OPERATING_MARGIN({ f -> f.operatingMarginPct?.let { "영업이익률은 ${formatPct(it)}입니다." } }),
    REVENUE_QOQ({ f -> if (!qoqApplicable(f)) null else f.revenueQoqPct?.let { growthSentence("직전 분기 대비 매출액", it) } }),
    OPERATING_PROFIT_QOQ({ f -> if (!qoqApplicable(f)) null else f.operatingProfitQoqPct?.let { growthSentence("직전 분기 대비 영업이익", it) } }),
    OPERATING_PROFIT_QOQ_TURN({ f ->
        if (!qoqApplicable(f)) null else turnSentence("직전 분기 대비", f.previousQuarterOperatingProfitKrw, f.operatingProfitKrw)
    }),
    REVENUE_YOY({ f -> f.revenueYoyPct?.let { growthSentence("${yoyBase(f)} 매출액", it) } }),
    OPERATING_PROFIT_YOY({ f -> f.operatingProfitYoyPct?.let { growthSentence("${yoyBase(f)} 영업이익", it) } }),
    OPERATING_PROFIT_YOY_TURN({ f -> turnSentence(yoyBase(f), f.priorYearOperatingProfitKrw, f.operatingProfitKrw) }),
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

        /**
         * 흑자·적자 전환 문장. 방향어 없이 상태만 쓴다(적자 축소를 "증가"로 읽히게 하지 않는다).
         * 0은 흑자도 적자도 아니므로 기준값 또는 이번 값이 0이면 null(문장 생략).
         * 둘 다 양수면 증감률 틀이 맡으므로 null이다.
         */
        fun turnSentence(subject: String, base: Long?, current: Long): String? {
            if (base == null || base == 0L || current == 0L) return null
            return when {
                base > 0L && current < 0L -> "$subject 영업이익은 적자로 전환했습니다."
                base < 0L && current > 0L -> "$subject 영업이익은 흑자로 전환했습니다."
                base < 0L && current < 0L -> "$subject 영업이익은 적자가 이어졌습니다."
                else -> null
            }
        }

        /** 직전 분기 비교는 분기 값에서만 쓴다. 연간 원자료에는 직전 분기가 없으므로 QoQ 틀은 연간에서 null이다(방어). */
        fun qoqApplicable(facts: EarningsFacts): Boolean = facts.valueScope != DartValueScope.ANNUAL_12M

        /** 연간 값은 "전년 대비", 분기 값은 "전년 동기 대비"로 쓴다. */
        fun yoyBase(facts: EarningsFacts): String =
            if (facts.valueScope == DartValueScope.ANNUAL_12M) "전년 대비" else "전년 동기 대비"
    }
}

/** 선택된 틀 ID 목록을 검사하고 문장으로 펼친다. 허용 목록 밖이면 버린다(fail-closed). */
internal object EarningsSentenceComposer {
    /**
     * 증감·전환 계열(두 기준 QoQ·YoY × 매출·영업이익, 전환 틀 포함)과 출처 틀은 모델 선택과 상관없이 항상 넣는다(Owner 결정, RPL-327).
     * 사실 값이 없는 틀은 render가 null이라 빠진다. 한 기준만 나가면 다른 기준의 변화가 빠지므로 항상 전체를 검토한다.
     */
    private val ALWAYS_TEMPLATES: Set<EarningsSentenceTemplate> = setOf(
        EarningsSentenceTemplate.SOURCE_RECEIPT,
        EarningsSentenceTemplate.REVENUE_QOQ,
        EarningsSentenceTemplate.OPERATING_PROFIT_QOQ,
        EarningsSentenceTemplate.OPERATING_PROFIT_QOQ_TURN,
        EarningsSentenceTemplate.REVENUE_YOY,
        EarningsSentenceTemplate.OPERATING_PROFIT_YOY,
        EarningsSentenceTemplate.OPERATING_PROFIT_YOY_TURN,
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
        // 증감·전환·출처 틀은 선택과 무관하게 항상 포함한다. 모델 선택은 금액·이익률 틀에만 영향을 준다.
        chosen.addAll(ALWAYS_TEMPLATES)
        // 출력 순서는 틀 정의 순서로 고정한다. 모델이 고른 순서는 쓰지 않는다.
        val rendered = EarningsSentenceTemplate.entries
            .filter { it in chosen }
            .mapNotNull { t -> t.render(facts)?.let { t to it } }
        // 분석 문장(출처 제외)이 하나도 없으면 근거만 남은 해석이 되므로 전체를 생략한다(RPL-327, 계약 규칙 8).
        if (rendered.none { it.first != EarningsSentenceTemplate.SOURCE_RECEIPT }) {
            return EarningsInterpretation(EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH, null)
        }
        val sentences = rendered.map { it.second }
        // 기간 머리문장은 항상 맨 앞에 붙인다. 기간을 알 수 없으면 해석 전체를 생략한다.
        val heading = facts.periodHeading()
            ?: return EarningsInterpretation(EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH, null)
        return EarningsInterpretation(
            EarningsInterpretationStatus.GENERATED,
            (listOf(heading) + sentences).joinToString(" "),
        )
    }
}

/** 한 자리 소수가 아닌 고정 2자리 표기. 해석 문장과 입력 텍스트가 같은 표기를 쓰게 한다. */
internal fun formatPct(value: BigDecimal): String =
    value.setScale(2, RoundingMode.HALF_UP).toPlainString() + "%"

internal fun formatKrw(value: Long): String = String.format(Locale.ROOT, "%,d", value) + "원"
