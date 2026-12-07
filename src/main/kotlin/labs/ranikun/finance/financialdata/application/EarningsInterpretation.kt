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
    /** 보고서 기간 표기("3분기" 등). 문장 틀이 회계연도와 함께 쓴다. */
    fun periodLabel(): String = period.periodLabel()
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

    /** 고른 문장 틀 중 사실 값이 있는 틀이 하나도 없어 문장을 만들 수 없음. 계약 문서: 숫자·부호·항목·단위 불일치 계열. */
    OMITTED_NUMERIC_MISMATCH,

    /** 모델 선택이 허용 목록 밖임(알 수 없는 틀 ID, 중복 ID, 빈 목록). 권유·전망 표현 등 정책 위반 계열. */
    OMITTED_POLICY_VIOLATION,
}

/**
 * 코드가 소유한 문장 틀. 모델은 이 ID만 고를 수 있고, 문장의 모든 글자(숫자·단위·기간·방향어)는 여기서 사실 값으로 만든다.
 * 자유 문장이 응답에 들어갈 경로가 없으므로, 틀린 숫자·방향·항목·권유 문장이 구조적으로 나올 수 없다.
 * R1·Delta 반례(V1~V7·N1·S1·A~M)는 모두 모델이 쓴 자유 문장을 전제로 하므로 이 구조에서 성립하지 않는다.
 * 방향어는 증감률의 부호로만 정하며, 값은 절댓값으로 쓴다(방향어가 부호를 대신한다).
 */
enum class EarningsSentenceTemplate(private val builder: (EarningsFacts) -> String?) {
    REVENUE_AMOUNT({ f -> "${f.bsnsYear}년 ${f.periodLabel()} 기준 매출액은 ${formatKrw(f.revenueKrw)}입니다." }),
    OPERATING_PROFIT_AMOUNT({ f -> "영업이익은 ${formatKrw(f.operatingProfitKrw)}입니다." }),
    OPERATING_MARGIN({ f -> f.operatingMarginPct?.let { "영업이익률은 ${formatPct(it)}입니다." } }),
    REVENUE_QOQ({ f -> f.revenueQoqPct?.let { growthSentence("직전 분기 대비 매출액", it) } }),
    OPERATING_PROFIT_QOQ({ f -> f.operatingProfitQoqPct?.let { growthSentence("직전 분기 대비 영업이익", it) } }),
    REVENUE_YOY({ f -> f.revenueYoyPct?.let { growthSentence("전년 동기 대비 매출액", it) } }),
    OPERATING_PROFIT_YOY({ f -> f.operatingProfitYoyPct?.let { growthSentence("전년 동기 대비 영업이익", it) } }),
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

/** 선택된 틀 ID 목록을 검사하고 문장으로 펼친다. 허용 목록 밖이면 버린다(fail-closed). */
internal object EarningsSentenceComposer {
    fun compose(selected: List<String>?, facts: EarningsFacts): EarningsInterpretation {
        if (selected == null) return EarningsInterpretation(EarningsInterpretationStatus.UNAVAILABLE, null)
        if (selected.isEmpty() || selected.toSet().size != selected.size) {
            return EarningsInterpretation(EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION, null)
        }
        val templates = selected.map { id ->
            EarningsSentenceTemplate.entries.firstOrNull { it.name == id }
                ?: return EarningsInterpretation(EarningsInterpretationStatus.OMITTED_POLICY_VIOLATION, null)
        }
        val sentences = templates.mapNotNull { it.render(facts) }
        if (sentences.isEmpty()) {
            return EarningsInterpretation(EarningsInterpretationStatus.OMITTED_NUMERIC_MISMATCH, null)
        }
        return EarningsInterpretation(EarningsInterpretationStatus.GENERATED, sentences.joinToString(" "))
    }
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
