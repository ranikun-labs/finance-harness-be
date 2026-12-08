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
    fun `연도 해석 실패와 모호 처리`() {
        assertUnresolved("가나다전자 1분기", DartQuestionUnresolvedReason.NO_YEAR)
        assertUnresolved("가나다전자 2024년 1분기 작년", DartQuestionUnresolvedReason.AMBIGUOUS_YEAR)
        assertUnresolved("가나다전자 작년 대비 올해 1분기", DartQuestionUnresolvedReason.AMBIGUOUS_YEAR)
        assertUnresolved("가나다전자 2014년 1분기", DartQuestionUnresolvedReason.UNSUPPORTED_YEAR)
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
