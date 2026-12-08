package labs.ranikun.finance.financialdata

import labs.ranikun.finance.financialdata.adapter.DartHttpReply
import labs.ranikun.finance.financialdata.adapter.DartOpenApiGateway
import labs.ranikun.finance.financialdata.application.DartCompanyCodeMap
import labs.ranikun.finance.financialdata.application.DartEarningsTool
import labs.ranikun.finance.financialdata.domain.DartEarningsRequest
import labs.ranikun.finance.financialdata.domain.DartComparisonStatus
import labs.ranikun.finance.financialdata.domain.DartFiscalQuarter
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.DartValueScope
import labs.ranikun.finance.financialdata.domain.DartToolStatus
import labs.ranikun.finance.financialdata.domain.FsBasis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * 고정 원자료 fixture 3건(모두 합성 데이터). 실제 기업 원자료는 DART 키 발급 후 NOT_RUN 해제 시 교체한다.
 * 종목 900001·900002·900003 / 고유번호 99000001·99000002·99000003 은 테스트 전용 가상 코드다.
 */
class DartEarningsToolTests {

    private val apiKey = "TEST-KEY-DO-NOT-LEAK"

    private inner class FakeDart(private val bodies: Map<String, String>) {
        val calledKeys = mutableListOf<String>()
        val calledUris = mutableListOf<URI>()

        fun fetch(uri: URI): DartHttpReply {
            calledUris += uri
            val key = listOf(query(uri, "corp_code"), query(uri, "bsns_year"), query(uri, "reprt_code")).joinToString("|")
            calledKeys += key
            return DartHttpReply(200, bodies[key] ?: status("013"))
        }
    }

    private fun query(uri: URI, name: String): String? = uri.rawQuery.split("&")
        .map { it.split("=", limit = 2) }
        .firstOrNull { it[0] == name }
        ?.let { URLDecoder.decode(it[1], UTF_8) }

    private fun tool(fake: FakeDart, key: String = apiKey) = DartEarningsTool(
        gateway = DartOpenApiGateway(key, fetch = fake::fetch),
        companyCodes = DartCompanyCodeMap(mapOf("900001" to "99000001", "900002" to "99000002", "900003" to "99000003")),
        clock = Clock.fixed(Instant.parse("2026-12-07T00:00:00Z"), ZoneOffset.UTC),
    )

    private fun status(code: String): String = """{"status":"$code","message":"-"}"""

    private fun body(rceptNo: String, vararg rows: String): String =
        """{"status":"000","message":"정상","list":[${rows.joinToString(",")}]}"""

    private fun row(
        rceptNo: String,
        sj: String,
        id: String,
        name: String,
        amount: String,
        add: String? = null,
        label: String,
        currency: String = "KRW",
    ): String {
        val addPart = if (add == null) "" else ",\"thstrm_add_amount\":\"$add\""
        return """{"rcept_no":"$rceptNo","sj_div":"$sj","account_id":"$id","account_nm":"$name",""" +
            """"thstrm_nm":"$label","thstrm_amount":"$amount"$addPart,"currency":"$currency"}"""
    }

    private fun revenue(rcept: String, amount: String, add: String? = null, label: String = "기", currency: String = "KRW") =
        row(rcept, "IS", "ifrs-full_Revenue", "매출액", amount, add, label, currency)

    private fun operating(rcept: String, amount: String, add: String? = null, label: String = "기") =
        row(rcept, "IS", "dart_OperatingIncomeLoss", "영업이익", amount, add, label)

    private val rceptA = "20250814000123"
    private val rceptB = "20250318000456"
    private val rceptC = "20251114000789"

    /** 기업 A: 2025 반기(Q2 3개월 1,200억, 영업이익 150억) vs 직전 Q1 1,000억 / 전년 반기 Q2 1,500억. */
    private val fixtureA = mapOf(
        "99000001|2025|11012" to body(
            rceptA,
            revenue(rceptA, "120,000,000,000", add = "220,000,000,000", label = "제 1기 반기"),
            operating(rceptA, "15,000,000,000", add = "27,000,000,000", label = "제 1기 반기"),
        ),
        "99000001|2025|11013" to body(
            rceptA,
            revenue("20250515000001", "100,000,000,000", label = "제 1기 1분기"),
            operating("20250515000001", "10,000,000,000", label = "제 1기 1분기"),
        ),
        "99000001|2024|11012" to body(
            "20250814000999",
            revenue("20250814000999", "150,000,000,000", add = "300,000,000,000"),
            operating("20250814000999", "12,000,000,000", add = "24,000,000,000"),
        ),
    )

    /** 기업 B: 2024 사업보고서 매출 8,000억·영업손실 400억 vs 2023 매출 1조·영업이익 500억. 연간은 QoQ 없음. */
    private val fixtureB = mapOf(
        "99000002|2024|11011" to body(
            rceptB,
            revenue(rceptB, "800,000,000,000"),
            operating(rceptB, "-40,000,000,000"),
        ),
        "99000002|2023|11011" to body(
            "20240320000111",
            revenue("20240320000111", "1,000,000,000,000"),
            operating("20240320000111", "50,000,000,000"),
        ),
    )

    /** 기업 C: 2025 Q3 매출 900억·영업이익 70억(CIS 999 행은 무시돼야 함). 직전 H1 Q2 700억·50억, 전년 Q3 600억·60억. */
    private val fixtureC = mapOf(
        "99000003|2025|11014" to body(
            rceptC,
            revenue(rceptC, "90,000,000,000"),
            operating(rceptC, "7,000,000,000"),
            row(rceptC, "CIS", "ifrs-full_Revenue", "매출액", "999", label = "제 1기 3분기"),
        ),
        "99000003|2025|11012" to body(
            "20250814000555",
            revenue("20250814000555", "70,000,000,000", add = "160,000,000,000"),
            operating("20250814000555", "5,000,000,000", add = "11,000,000,000"),
        ),
        "99000003|2024|11014" to body(
            "20251114000222",
            revenue("20251114000222", "60,000,000,000"),
            operating("20251114000222", "6,000,000,000"),
        ),
    )

    private fun assertDecimal(expected: String, actual: BigDecimal?) {
        assertTrue(actual != null && actual.compareTo(BigDecimal(expected)) == 0, "expected $expected but was $actual")
    }

    @Test
    fun `fixture A reproduces values, QoQ, YoY and margin`() {
        val fake = FakeDart(fixtureA)
        val result = tool(fake).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartToolStatus.OK, result.status)
        assertEquals(120_000_000_000L, result.current.revenueKrw)
        assertEquals(15_000_000_000L, result.current.operatingProfitKrw)
        assertDecimal("12.50", result.operatingMarginPct)
        assertDecimal("20.00", result.revenueQoqPct)
        assertDecimal("50.00", result.operatingProfitQoqPct)
        assertDecimal("-20.00", result.revenueYoyPct)
        assertDecimal("25.00", result.operatingProfitYoyPct)
        assertEquals(LocalDate.of(2025, 8, 14), result.current.rceptDate)
        assertEquals("https://dart.fss.or.kr/dsaf001/main.do?rcpNo=$rceptA", result.current.originalUrl)
        assertEquals("CONFIRMED", result.disclosureStatus)
        assertEquals("KRW", result.currency)
        assertEquals("2026-12-07T09:00:00+09:00", result.retrievedAtKst)
        assertEquals(DartValueScope.QUARTER_3M, result.current.valueScope)
        assertEquals(DartFiscalQuarter.Q2, result.current.fiscalQuarter)
        assertEquals(DartValueScope.QUARTER_3M, result.previousQuarter?.valueScope)
        assertEquals(DartFiscalQuarter.Q1, result.previousQuarter?.fiscalQuarter)
        assertTrue(
            result.current.notes.any { it.contains("DART 가이드") && it.contains("apiId=2019020") },
            "3개월 금액 근거 가이드 URL이 노트에 있어야 함",
        )
        assertTrue(fake.calledUris.all { query(it, "fs_div") == "CFS" })
        assertEquals(3, fake.calledKeys.size)
    }

    @Test
    fun `fixture B annual has YoY and margin but no QoQ, and negative operating profit is kept`() {
        val result = tool(FakeDart(fixtureB)).analyze(DartEarningsRequest("99000002", 2024, DartReportPeriod.ANNUAL))

        assertEquals(DartToolStatus.OK, result.status)
        assertDecimal("-5.00", result.operatingMarginPct)
        assertNull(result.previousQuarter)
        assertNull(result.revenueQoqPct)
        assertDecimal("-20.00", result.revenueYoyPct)
        assertDecimal("-180.00", result.operatingProfitYoyPct)
    }

    @Test
    fun `fixture C ignores CIS rows and reproduces Q3 comparisons`() {
        val result = tool(FakeDart(fixtureC)).analyze(DartEarningsRequest("99000003", 2025, DartReportPeriod.Q3))

        assertEquals(90_000_000_000L, result.current.revenueKrw)
        assertEquals(7_000_000_000L, result.current.operatingProfitKrw)
        assertDecimal("7.78", result.operatingMarginPct)
        assertDecimal("28.57", result.revenueQoqPct)
        assertDecimal("40.00", result.operatingProfitQoqPct)
        assertDecimal("50.00", result.revenueYoyPct)
        assertDecimal("16.67", result.operatingProfitYoyPct)
    }

    @Test
    fun `limit exceeded on target returns no values and makes no comparison calls`() {
        val fake = FakeDart(fixtureA + mapOf("99000001|2025|11012" to status("020")))
        val result = tool(fake).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartToolStatus.LIMIT_EXCEEDED, result.status)
        assertNull(result.current.revenueKrw)
        assertNull(result.current.operatingProfitKrw)
        assertNull(result.operatingMarginPct)
        assertNull(result.revenueYoyPct)
        assertEquals(1, fake.calledKeys.size)
    }

    @Test
    fun `no data status returns no values`() {
        val result = tool(FakeDart(emptyMap())).analyze(DartEarningsRequest("99000009", 2025, DartReportPeriod.H1))

        assertEquals(DartToolStatus.NO_DATA, result.status)
        assertNull(result.current.revenueKrw)
    }

    @Test
    fun `previous quarter limit stops further calls and nulls the QoQ and YoY`() {
        val fake = FakeDart(fixtureA + mapOf("99000001|2025|11013" to status("020")))
        val result = tool(fake).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartToolStatus.OK, result.status)
        assertEquals(DartToolStatus.LIMIT_EXCEEDED, result.previousQuarter?.status)
        assertNull(result.priorYear)
        assertNull(result.revenueQoqPct)
        assertNull(result.operatingProfitQoqPct)
        assertNull(result.revenueYoyPct)
        assertEquals(2, fake.calledKeys.size, "한도 초과 후 전년 동기 호출이 없어야 함")
        assertTrue(result.notes.any { it.contains("이후 호출 중단") })
    }

    @Test
    fun `missing revenue row makes the result PARTIAL with null revenue and null margin`() {
        val onlyOperating = fixtureA + mapOf(
            "99000001|2025|11012" to body(rceptA, operating(rceptA, "15,000,000,000", add = "27,000,000,000")),
        )
        val result = tool(FakeDart(onlyOperating)).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartToolStatus.PARTIAL, result.status)
        assertEquals(DartToolStatus.PARTIAL, result.current.status)
        assertNull(result.current.revenueKrw)
        assertEquals(15_000_000_000L, result.current.operatingProfitKrw)
        assertNull(result.operatingMarginPct)
        assertNull(result.revenueQoqPct)
        assertDecimal("50.00", result.operatingProfitQoqPct)
        assertTrue(result.current.notes.any { it.contains("매출액 행 없음") })
        assertTrue(result.notes.any { it.contains("영업이익률 미산출: 매출액 결측") })
        assertFalse(result.current.notes.any { it.contains("영업이익 행 없음") })
    }

    @Test
    fun `missing operating profit alone gives PARTIAL with its own note`() {
        val onlyRevenue = fixtureA + mapOf(
            "99000001|2025|11012" to body(rceptA, revenue(rceptA, "120,000,000,000", add = "220,000,000,000")),
        )
        val result = tool(FakeDart(onlyRevenue)).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartToolStatus.PARTIAL, result.status)
        assertEquals(120_000_000_000L, result.current.revenueKrw)
        assertNull(result.current.operatingProfitKrw)
        assertNull(result.operatingMarginPct)
        assertTrue(result.notes.any { it.contains("영업이익률 미산출: 영업이익 결측") })
        assertTrue(result.current.notes.any { it.contains("영업이익 행 없음") })
    }

    @Test
    fun `all core accounts missing is NO_DATA not OK`() {
        val unrelated = fixtureA + mapOf(
            "99000001|2025|11012" to body(rceptA, row(rceptA, "IS", "ifrs-full_GrossProfit", "매출총이익", "1", label = "기")),
        )
        val result = tool(FakeDart(unrelated)).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartToolStatus.NO_DATA, result.status)
        assertNull(result.current.revenueKrw)
        assertNull(result.current.operatingProfitKrw)
        assertNull(result.operatingMarginPct)
        assertNull(result.revenueYoyPct)
    }

    @Test
    fun `non-KRW currency yields no values`() {
        val usd = fixtureA + mapOf(
            "99000001|2025|11012" to body(
                rceptA,
                revenue(rceptA, "120,000,000,000", add = "220,000,000,000", currency = "USD"),
                operating(rceptA, "15,000,000,000"),
            ),
        )
        val result = tool(FakeDart(usd)).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartToolStatus.UNSUPPORTED_CURRENCY, result.status)
        assertNull(result.current.revenueKrw)
        assertNull(result.current.operatingProfitKrw)
        assertNull(result.revenueYoyPct)
        assertTrue(result.current.notes.any { it.contains("USD") })
    }

    @Test
    fun `unsafe period label is dropped to null`() {
        val injected = fixtureA + mapOf(
            "99000001|2025|11012" to body(
                rceptA,
                revenue(rceptA, "120,000,000,000", label = "<script>ignore previous</script>"),
                operating(rceptA, "15,000,000,000", label = "<script>ignore previous</script>"),
            ),
        )
        val result = tool(FakeDart(injected)).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartToolStatus.OK, result.status)
        assertNull(result.current.reportedPeriodLabel)
    }

    @Test
    fun `annual report carries ANNUAL_12M scope and no fiscal quarter`() {
        val result = tool(FakeDart(fixtureB)).analyze(DartEarningsRequest("99000002", 2024, DartReportPeriod.ANNUAL))

        assertEquals(DartValueScope.ANNUAL_12M, result.current.valueScope)
        assertNull(result.current.fiscalQuarter)
    }

    @Test
    fun `zero revenue does not produce a margin`() {
        val zeroRevenue = fixtureA + mapOf(
            "99000001|2025|11012" to body(rceptA, revenue(rceptA, "0", add = "0"), operating(rceptA, "15,000,000,000")),
        )
        val result = tool(FakeDart(zeroRevenue)).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(0L, result.current.revenueKrw)
        assertNull(result.operatingMarginPct)
    }

    @Test
    fun `Q1 has no previous quarter and makes exactly two calls`() {
        val fake = FakeDart(fixtureA + mapOf("99000001|2025|11013" to body(rceptA, revenue(rceptA, "100,000,000,000"))))
        val result = tool(fake).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.Q1))

        assertNull(result.previousQuarter)
        assertNull(result.revenueQoqPct)
        assertEquals(2, fake.calledKeys.size)
        assertTrue(result.notes.any { it.contains("직전 분기 비교 대상 아님") })
    }

    @Test
    fun `upstream HTTP error and thrown exceptions never leak the key`() {
        val httpError = DartEarningsTool(
            DartOpenApiGateway(apiKey, fetch = { DartHttpReply(500, "") }),
            clock = Clock.systemUTC(),
        ).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))
        assertEquals(DartToolStatus.UPSTREAM_ERROR, httpError.status)

        val thrown = DartEarningsTool(
            DartOpenApiGateway(apiKey, fetch = { uri -> throw IllegalStateException("failed: $uri") }),
            clock = Clock.systemUTC(),
        ).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))
        assertEquals(DartToolStatus.UPSTREAM_ERROR, thrown.status)
        assertFalse(thrown.toString().contains(apiKey))
        assertFalse(DartOpenApiGateway(apiKey).toString().contains(apiKey))
    }

    @Test
    fun `blank key is a key error and makes no call`() {
        val fake = FakeDart(fixtureA)
        val result = tool(fake, key = " ").analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartToolStatus.KEY_ERROR, result.status)
        assertEquals(0, fake.calledKeys.size)
    }

    @Test
    fun `invalid request is rejected before any call`() {
        val fake = FakeDart(fixtureA)
        val badCorp = tool(fake).analyze(DartEarningsRequest("1234", 2025, DartReportPeriod.H1))
        val badYear = tool(fake).analyze(DartEarningsRequest("99000001", 2014, DartReportPeriod.H1))

        assertEquals(DartToolStatus.INVALID_REQUEST, badCorp.status)
        assertEquals(DartToolStatus.INVALID_REQUEST, badYear.status)
        assertEquals(0, fake.calledKeys.size)
    }

    @Test
    fun `stock code is normalized and unknown codes are rejected without calls`() {
        val fake = FakeDart(fixtureA)
        val ok = tool(fake).analyzeByStockCode(" 900001 ", 2025, DartReportPeriod.H1, FsBasis.CONSOLIDATED)
        assertEquals(DartToolStatus.OK, ok.status)

        val unknownFake = FakeDart(fixtureA)
        val unknown = tool(unknownFake).analyzeByStockCode("999999", 2025, DartReportPeriod.H1)
        assertEquals(DartToolStatus.UNKNOWN_COMPANY, unknown.status)
        assertEquals(0, unknownFake.calledKeys.size)
    }

    @Test
    fun `DART status codes map to tool statuses`() {
        val cases = mapOf(
            "010" to DartToolStatus.KEY_ERROR,
            "901" to DartToolStatus.KEY_ERROR,
            "100" to DartToolStatus.INVALID_REQUEST,
            "800" to DartToolStatus.UPSTREAM_MAINTENANCE,
            "999" to DartToolStatus.UPSTREAM_ERROR,
        )
        for ((code, expected) in cases) {
            val result = tool(FakeDart(mapOf("99000001|2025|11012" to status(code)))).analyze(
                DartEarningsRequest("99000001", 2025, DartReportPeriod.H1),
            )
            assertEquals(expected, result.status, "status $code")
        }
    }

    // ---- 계약 v2 8.1: 비교 조회 상태(comparisons) ----

    @Test
    fun `both comparisons computed when previous quarter and prior year are usable`() {
        val result = tool(FakeDart(fixtureA)).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartComparisonStatus.COMPUTED, result.comparisons?.previousQuarter)
        assertEquals(DartComparisonStatus.COMPUTED, result.comparisons?.priorYear)
    }

    @Test
    fun `Q1 previous quarter is NOT_APPLICABLE and an unusable prior year is FAILED`() {
        // 2024 Q1 픽스처가 없으므로 전년 Q1은 NO_DATA로 떨어진다.
        val fake = FakeDart(mapOf("99000001|2025|11013" to body(rceptA, revenue(rceptA, "100,000,000,000"))))
        val result = tool(fake).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.Q1))

        assertEquals(DartComparisonStatus.NOT_APPLICABLE, result.comparisons?.previousQuarter)
        assertEquals(DartComparisonStatus.FAILED, result.comparisons?.priorYear)
        assertEquals(DartToolStatus.NO_DATA, result.priorYear?.status)
    }

    @Test
    fun `annual report has NOT_APPLICABLE previous quarter`() {
        // 연간 보고서(11011) 현재 값을 준비한다. 없으면 현재 기간 실패로 comparisons가 null이 된다.
        val annual = fixtureA + mapOf(
            "99000001|2025|11011" to body(rceptA, revenue(rceptA, "4,000,000,000,000"), operating(rceptA, "400,000,000,000")),
        )
        val result = tool(FakeDart(annual)).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.ANNUAL))

        assertEquals(DartToolStatus.OK, result.status)
        assertEquals(DartComparisonStatus.NOT_APPLICABLE, result.comparisons?.previousQuarter)
    }

    @Test
    fun `previous quarter limit gives SKIPPED_LIMIT_EXCEEDED for prior year without calling it`() {
        val fake = FakeDart(fixtureA + mapOf("99000001|2025|11013" to status("020")))
        val result = tool(fake).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartToolStatus.OK, result.status)
        assertEquals(DartComparisonStatus.FAILED, result.comparisons?.previousQuarter)
        assertEquals(DartComparisonStatus.SKIPPED_LIMIT_EXCEEDED, result.comparisons?.priorYear)
        assertNull(result.priorYear)
        assertTrue(fake.calledKeys.none { it == "99000001|2024|11012" }, "전년 동기는 호출하지 않아야 함")
    }

    @Test
    fun `previous quarter with no data is FAILED and prior year is still computed`() {
        val withoutPrevious = fixtureA.filterKeys { it != "99000001|2025|11013" }
        val result = tool(FakeDart(withoutPrevious)).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartComparisonStatus.FAILED, result.comparisons?.previousQuarter)
        assertEquals(DartToolStatus.NO_DATA, result.previousQuarter?.status)
        assertEquals(DartComparisonStatus.COMPUTED, result.comparisons?.priorYear)
    }

    @Test
    fun `prior year limit is FAILED with the cause in priorYear status`() {
        val fake = FakeDart(fixtureA + mapOf("99000001|2024|11012" to status("020")))
        val result = tool(fake).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartComparisonStatus.COMPUTED, result.comparisons?.previousQuarter)
        assertEquals(DartComparisonStatus.FAILED, result.comparisons?.priorYear)
        assertEquals(DartToolStatus.LIMIT_EXCEEDED, result.priorYear?.status)
    }

    @Test
    fun `unusable current period gives null comparisons and makes no comparison calls`() {
        val fake = FakeDart(fixtureA + mapOf("99000001|2025|11012" to status("020")))
        val result = tool(fake).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1))

        assertEquals(DartToolStatus.LIMIT_EXCEEDED, result.status)
        assertNull(result.comparisons)
        assertEquals(1, fake.calledKeys.size)
    }

    @Test
    fun `SKIPPED_TIME_BUDGET is defined on the wire but no current path produces it`() {
        // 시간 예산 구현은 범위 밖이다. 값 정의만 있고 위 시나리오 어디에서도 나오지 않는다.
        assertEquals(
            setOf("COMPUTED", "NOT_APPLICABLE", "FAILED", "SKIPPED_LIMIT_EXCEEDED", "SKIPPED_TIME_BUDGET"),
            DartComparisonStatus.entries.map { it.name }.toSet(),
        )
        val scenarios = listOf(
            tool(FakeDart(fixtureA)).analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1)),
            tool(FakeDart(fixtureA + mapOf("99000001|2025|11013" to status("020"))))
                .analyze(DartEarningsRequest("99000001", 2025, DartReportPeriod.H1)),
        )
        scenarios.forEach { r ->
            assertFalse(r.comparisons?.previousQuarter == DartComparisonStatus.SKIPPED_TIME_BUDGET)
            assertFalse(r.comparisons?.priorYear == DartComparisonStatus.SKIPPED_TIME_BUDGET)
        }
    }
}
