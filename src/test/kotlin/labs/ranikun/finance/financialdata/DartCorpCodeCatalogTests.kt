package labs.ranikun.finance.financialdata

import labs.ranikun.finance.financialdata.application.DartCorpCodeCatalog
import labs.ranikun.finance.financialdata.application.DartEarningsTool
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.DartToolStatus
import labs.ranikun.finance.financialdata.domain.FsBasis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** 회사 사전 적재기 테스트. 모든 데이터는 테스트 전용 가상 값이다(실제 corp_code를 쓰지 않는다). */
class DartCorpCodeCatalogTests {

    private fun fixtureText(): String =
        requireNotNull(javaClass.getResource("/finance/dart/corp-codes-fixture.tsv")) { "fixture 없음" }
            .readText(Charsets.UTF_8)

    @Test
    fun `fixture를 파싱하면 종목코드 매핑과 이름 검색이 된다`() {
        val catalog = DartCorpCodeCatalog.parse(fixtureText())

        assertEquals(7, catalog.size)
        assertEquals("99000001", catalog.companyCodeMap().corpCodeFor("900001"))
        assertEquals("900002", catalog.findByName("(주)가나다전자홀딩스").single().stockCode)
        assertEquals("900001", catalog.findByName("가 나 다 전자").single().stockCode)
        assertEquals(2, catalog.findByName("사아자화학").size)
        assertTrue(catalog.findByName("").isEmpty())
    }

    @Test
    fun `헤더만 있는 파일과 완전히 빈 텍스트는 빈 사전이다`() {
        assertEquals(0, DartCorpCodeCatalog.parse("${DartCorpCodeCatalog.HEADER}\n").size)
        assertEquals(0, DartCorpCodeCatalog.parse("").size)
        assertEquals(0, DartCorpCodeCatalog.parse("\n\n").size)
    }

    @Test
    fun `운영 리소스는 커밋된 상태에서 비어 있어 모든 회사가 UNKNOWN_COMPANY로 남는다`() {
        val catalog = DartCorpCodeCatalog.loadFromClasspath()
        assertEquals(0, catalog.size)

        var gatewayCalls = 0
        val tool = DartEarningsTool(
            gateway = { _, _, _, _ ->
                gatewayCalls += 1
                error("빈 사전에서는 DART를 호출하면 안 된다")
            },
            companyCodes = catalog.companyCodeMap(),
        )
        val analysis = tool.analyzeByStockCode("005930", 2024, DartReportPeriod.Q1, FsBasis.CONSOLIDATED)

        assertEquals(DartToolStatus.UNKNOWN_COMPANY, analysis.status)
        assertEquals(0, gatewayCalls)
        assertNull(catalog.findByStockCode("005930"))
    }

    @Test
    fun `형식이 틀린 행은 기동 시 예외로 막는다`() {
        val header = DartCorpCodeCatalog.HEADER
        assertThrows(IllegalArgumentException::class.java) { DartCorpCodeCatalog.parse("잘못된 헤더\n") }
        assertThrows(IllegalArgumentException::class.java) {
            DartCorpCodeCatalog.parse("$header\n12345\t99000001\t가짜\n")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DartCorpCodeCatalog.parse("$header\n900001\t9900001\t가짜\n")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DartCorpCodeCatalog.parse("$header\n900001\t99000001\t \n")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DartCorpCodeCatalog.parse("$header\n900001\t99000001\n")
        }
    }

    @Test
    fun `종목코드가 중복되면 예외로 막는다`() {
        assertThrows(IllegalArgumentException::class.java) {
            DartCorpCodeCatalog.parse("${DartCorpCodeCatalog.HEADER}\n900001\t99000001\t가\n900001\t99000002\t나\n")
        }
    }
}
