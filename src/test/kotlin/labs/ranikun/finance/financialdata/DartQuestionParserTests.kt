package labs.ranikun.finance.financialdata

import labs.ranikun.finance.financialdata.application.DartCorpCodeCatalog
import labs.ranikun.finance.financialdata.application.DartEarningsQueryResult
import labs.ranikun.finance.financialdata.application.DartEarningsQuestionOutcome
import labs.ranikun.finance.financialdata.application.DartEarningsQuestionService
import labs.ranikun.finance.financialdata.application.DartQuestionGuide
import labs.ranikun.finance.financialdata.application.DartQuestionParseResult
import labs.ranikun.finance.financialdata.application.DartQuestionParser
import labs.ranikun.finance.financialdata.application.DartQuestionUnresolvedReason
import labs.ranikun.finance.financialdata.application.EarningsQueryStatus
import labs.ranikun.finance.financialdata.application.EarningsInterpretation
import labs.ranikun.finance.financialdata.application.EarningsInterpretationStatus
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.FsBasis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

/** 질문 파서 표 기반 테스트. 기준 시각은 2026-12-08 Asia/Seoul로 고정한다(작년=2025, 올해=2026). */
class DartQuestionParserTests {

    private val clock = Clock.fixed(Instant.parse("2026-12-08T03:00:00Z"), ZoneId.of("Asia/Seoul"))
    private val catalog = DartCorpCodeCatalog.parse(
        requireNotNull(javaClass.getResource("/finance/dart/corp-codes-fixture.tsv")).readText(Charsets.UTF_8),
    )
    private val parser = DartQuestionParser(catalog, clock)

    private data class Resolved(
        val stock: String,
        val year: Int,
        val period: DartReportPeriod,
        val basis: FsBasis,
    )

    private fun resolved(stock: String, year: Int, period: DartReportPeriod, basis: FsBasis = FsBasis.CONSOLIDATED) =
        Resolved(stock, year, period, basis)

    private fun assertResolved(question: String, expected: Resolved) {
        val actual = parser.parse(question)
        assertTrue(actual is DartQuestionParseResult.Resolved, "해석돼야 함: $question -> $actual")
        actual as DartQuestionParseResult.Resolved
        assertEquals(expected, Resolved(actual.stockCode, actual.bsnsYear, actual.period, actual.basis), question)
    }

    private fun assertCorpName(question: String, expectedName: String) {
        val actual = parser.parse(question)
        assertTrue(actual is DartQuestionParseResult.Resolved, "해석돼야 함: $question -> $actual")
        assertEquals(expectedName, (actual as DartQuestionParseResult.Resolved).corpName, question)
    }

    private fun assertUnresolved(question: String, reason: DartQuestionUnresolvedReason) {
        val actual = parser.parse(question)
        assertEquals(
            DartQuestionParseResult.Unresolved(reason, DartQuestionGuide("/app/analysis")),
            actual,
            question,
        )
    }

    @Test
    fun `정상 질문은 종목·연도·기간·구분을 결정적으로 만든다`() {
        assertResolved("가나다전자 2024년 1분기 실적", resolved("900001", 2024, DartReportPeriod.Q1))
        assertResolved("가나다전자 24년 3분기 별도", resolved("900001", 2024, DartReportPeriod.Q3, FsBasis.SEPARATE))
        assertResolved("900003 작년 연간", resolved("900003", 2025, DartReportPeriod.ANNUAL))
        assertResolved("라마바제약의 올해 Q2 연결 실적", resolved("900003", 2026, DartReportPeriod.H1))
        assertResolved("라마바제약 2023 사업보고서", resolved("900003", 2023, DartReportPeriod.ANNUAL))
    }

    @Test
    fun `회사명 표기 변형과 조사 처리`() {
        assertResolved("㈜가나다전자홀딩스 2024년 1분기", resolved("900002", 2024, DartReportPeriod.Q1))
        assertResolved("주식회사 가나다전자홀딩스 2024년 1분기", resolved("900002", 2024, DartReportPeriod.Q1))
        assertResolved("가나다전자의 2024년 1분기", resolved("900001", 2024, DartReportPeriod.Q1))
        assertResolved("가나다전자 2024년 1Q", resolved("900001", 2024, DartReportPeriod.Q1))
        assertResolved("가나다전자 2024년 q1", resolved("900001", 2024, DartReportPeriod.Q1))
        assertResolved("가나다전자 2024년 1분기 가나다전자", resolved("900001", 2024, DartReportPeriod.Q1))
    }

    @Test
    fun `종목코드만 있는 질문도 해석한다`() {
        assertResolved("900001 2024년 1분기", resolved("900001", 2024, DartReportPeriod.Q1))
    }

    @Test
    fun `연결과 별도 기본값과 모호 처리`() {
        assertResolved("가나다전자 2024년 1분기", resolved("900001", 2024, DartReportPeriod.Q1, FsBasis.CONSOLIDATED))
        assertUnresolved("가나다전자 2024년 1분기 연결 별도", DartQuestionUnresolvedReason.AMBIGUOUS_BASIS)
    }

    @Test
    fun `회사 해석 실패는 모두 UNRESOLVED_QUESTION이고 DART를 부르지 않는 결과다`() {
        assertUnresolved("없는회사 2024년 1분기", DartQuestionUnresolvedReason.NO_COMPANY)
        assertUnresolved("가나다 2024년 1분기", DartQuestionUnresolvedReason.NO_COMPANY)
        assertUnresolved("999999 2024년 1분기", DartQuestionUnresolvedReason.NO_COMPANY)
        assertUnresolved("", DartQuestionUnresolvedReason.NO_COMPANY)
        assertUnresolved("사아자화학 2024년 연간", DartQuestionUnresolvedReason.AMBIGUOUS_COMPANY)
        assertUnresolved("900001 900003 2024년 1분기", DartQuestionUnresolvedReason.AMBIGUOUS_COMPANY)
    }

    @Test
    fun `회사명 뒤에 비회사 말이 붙으면 모회사로 확정하지 않는다`() {
        // 사전에 없는 자회사명("가나다전자 바이오")을 모회사("가나다전자")로 읽으면 안 된다.
        assertUnresolved("가나다전자 바이오 2024년 1분기", DartQuestionUnresolvedReason.NO_COMPANY)
        assertUnresolved("가나다 전자 바이오 2024년 1분기", DartQuestionUnresolvedReason.NO_COMPANY)
        // 붙여 쓴 이름은 사전에 없으므로 그대로 NO_COMPANY다.
        assertUnresolved("가나다전자바이오 2024년 1분기", DartQuestionUnresolvedReason.NO_COMPANY)
        // 비회사 어휘(지표어·연결·조사)가 뒤에 오면 회사명을 확정한다.
        assertResolved("가나다전자 실적 2024년 1분기", resolved("900001", 2024, DartReportPeriod.Q1))
        assertResolved("가나다전자 연결 2024년 1분기", resolved("900001", 2024, DartReportPeriod.Q1))
        assertResolved("가나다전자 의 2024년 1분기", resolved("900001", 2024, DartReportPeriod.Q1))
        assertResolved("가나다전자 2024년 1분기 실적은?", resolved("900001", 2024, DartReportPeriod.Q1))
    }

    @Test
    fun `띄어 쓴 이름이 사전에 둘 이상이면 모호로 남는다`() {
        // "LG 전자"와 "LG전자"는 정규화하면 같은 이름이라 모호가 맞다. 회귀 방지.
        assertUnresolved("LG 전자 2024년 1분기", DartQuestionUnresolvedReason.AMBIGUOUS_COMPANY)
        assertUnresolved("LG전자 2024년 1분기", DartQuestionUnresolvedReason.AMBIGUOUS_COMPANY)
    }

    @Test
    fun `해석된 회사명을 결과에 담는다`() {
        assertCorpName("가나다전자 2024년 1분기", "가나다전자")
        assertCorpName("가나다 전자 2024년 1분기", "가나다전자")
        assertCorpName("주식회사 가나다전자홀딩스 2024년 1분기", "㈜가나다전자홀딩스")
    }

    @Test
    fun `연도 해석 실패와 모호 처리`() {
        assertUnresolved("가나다전자 1분기", DartQuestionUnresolvedReason.NO_YEAR)
        assertUnresolved("가나다전자 2024년 1분기 작년", DartQuestionUnresolvedReason.AMBIGUOUS_YEAR)
        assertUnresolved("가나다전자 작년 대비 올해 1분기", DartQuestionUnresolvedReason.AMBIGUOUS_YEAR)
        assertUnresolved("가나다전자 2014년 1분기", DartQuestionUnresolvedReason.UNSUPPORTED_YEAR)
    }

    @Test
    fun `두 자리 연도와 기준 연도 상한은 기준 시각 2026으로 막는다`() {
        // 30년은 2030, 99년은 2099로 읽혀 미래 연도가 되므로 거부한다(계약 3.0절).
        assertUnresolved("가나다전자 30년 1분기", DartQuestionUnresolvedReason.UNSUPPORTED_YEAR)
        assertUnresolved("가나다전자 99년 1분기", DartQuestionUnresolvedReason.UNSUPPORTED_YEAR)
        assertUnresolved("가나다전자 2027년 1분기", DartQuestionUnresolvedReason.UNSUPPORTED_YEAR)
        // 경계: 기준 연도(2026)는 허용하고, 두 자리 26년도 같은 연도다.
        assertResolved("가나다전자 2026년 1분기", resolved("900001", 2026, DartReportPeriod.Q1))
        assertResolved("가나다전자 26년 1분기", resolved("900001", 2026, DartReportPeriod.Q1))
    }

    @Test
    fun `기간 해석 실패와 모호 처리`() {
        assertUnresolved("가나다전자 2024년", DartQuestionUnresolvedReason.NO_PERIOD)
        assertUnresolved("가나다전자 2024년 4분기", DartQuestionUnresolvedReason.UNSUPPORTED_PERIOD)
        assertUnresolved("가나다전자 2024년 상반기", DartQuestionUnresolvedReason.HALF_YEAR_UNDEFINED)
        assertUnresolved("가나다전자 2024년 2분기 상반기", DartQuestionUnresolvedReason.HALF_YEAR_UNDEFINED)
        assertUnresolved("가나다전자 2024 Q3 사업보고서", DartQuestionUnresolvedReason.AMBIGUOUS_PERIOD)
        assertUnresolved("가나다전자 2024년 1~4분기", DartQuestionUnresolvedReason.AMBIGUOUS_PERIOD)
        assertUnresolved("가나다전자 2024년 2~3분기", DartQuestionUnresolvedReason.AMBIGUOUS_PERIOD)
        assertUnresolved("가나다전자 2024년 1분기~3분기", DartQuestionUnresolvedReason.AMBIGUOUS_PERIOD)
    }

    @Test
    fun `회사명 뒤 단어에 조사가 붙어도 비회사 어휘로 본다 (RPL-380)`() {
        assertResolved("가나다전자 실적은 2024년 1분기", resolved("900001", 2024, DartReportPeriod.Q1))
        assertResolved("가나다전자 영업이익은 2024년 1분기", resolved("900001", 2024, DartReportPeriod.Q1))
        assertResolved("가나다전자 매출이 2024년 1분기", resolved("900001", 2024, DartReportPeriod.Q1))
        // 반례: 조사를 떼도 비회사 어휘가 아니면 여전히 회사명 뒤 모르는 말이다.
        assertUnresolved("가나다전자 바이오는 2024년 1분기", DartQuestionUnresolvedReason.NO_COMPANY)
    }

    @Test
    fun `지난해와 전년은 비회사 어휘이고 연도 실패로 안내한다 (RPL-380)`() {
        // 상대 표현으로 인정하지 않으므로 회사를 찾은 뒤 연도가 없다고 안내한다. 회사 실패로 안내하지 않는다.
        assertUnresolved("가나다전자 지난해 1분기", DartQuestionUnresolvedReason.NO_YEAR)
        assertUnresolved("가나다전자 전년 1분기", DartQuestionUnresolvedReason.NO_YEAR)
        assertUnresolved("가나다전자 전년도 1분기", DartQuestionUnresolvedReason.NO_YEAR)
    }

    @Test
    fun `종목코드 직접 입력에는 회사명 뒤 단어 규칙을 적용하지 않는다 (RPL-380)`() {
        assertResolved("900001 가나다전자 바이오 2024년 1분기", resolved("900001", 2024, DartReportPeriod.Q1))
        // 반례: 종목코드와 회사명이 다른 회사를 가리키면 기존처럼 모호로 남긴다.
        assertUnresolved("900002 가나다전자 2024년 1분기", DartQuestionUnresolvedReason.AMBIGUOUS_COMPANY)
        assertUnresolved("900003 가나다전자 바이오 2024년 1분기", DartQuestionUnresolvedReason.AMBIGUOUS_COMPANY)
        // 반례: 회사명만 있으면 규칙을 그대로 적용한다.
        assertUnresolved("가나다전자 바이오 2024년 1분기", DartQuestionUnresolvedReason.NO_COMPANY)
    }

    @Test
    fun `너무 긴 질문은 파싱하지 않고 거부한다`() {
        assertUnresolved("가".repeat(201) + " 가나다전자 2024년 1분기", DartQuestionUnresolvedReason.QUESTION_TOO_LONG)
    }

    @Test
    fun `빈 사전이면 모든 질문이 회사 해석 실패다`() {
        val emptyParser = DartQuestionParser(DartCorpCodeCatalog.EMPTY, clock)
        val result = emptyParser.parse("가나다전자 2024년 1분기")
        assertEquals(DartQuestionParseResult.Unresolved(DartQuestionUnresolvedReason.NO_COMPANY), result)
    }

    @Test
    fun `해석 실패면 조회 함수를 호출하지 않고 UNRESOLVED_QUESTION을 돌려준다`() {
        var queryCalls = 0
        val service = DartEarningsQuestionService(parser) { _ ->
            queryCalls += 1
            DartEarningsQueryResult(
                status = EarningsQueryStatus.OK,
                analysis = null,
                interpretation = EarningsInterpretation(EarningsInterpretationStatus.SKIPPED, null),
            )
        }

        val unresolved = service.ask("가나다 2024년 1분기")
        assertTrue(unresolved is DartEarningsQuestionOutcome.Unresolved)
        unresolved as DartEarningsQuestionOutcome.Unresolved
        assertEquals("UNRESOLVED_QUESTION", unresolved.status)
        assertEquals(DartQuestionUnresolvedReason.NO_COMPANY, unresolved.reason)
        assertEquals("/app/analysis", unresolved.guide.route)
        assertEquals(0, queryCalls)

        val answered = service.ask("가나다전자 2024년 1분기")
        assertTrue(answered is DartEarningsQuestionOutcome.Answered)
        assertEquals(1, queryCalls)
    }
}
