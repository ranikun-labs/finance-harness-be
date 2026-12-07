package labs.ranikun.finance.financialdata

import labs.ranikun.finance.financialdata.application.DartCompanyCodeMap
import labs.ranikun.finance.financialdata.application.DartEarningsTool
import labs.ranikun.finance.financialdata.application.DartStatementsGateway
import labs.ranikun.finance.financialdata.domain.DartAccountRow
import labs.ranikun.finance.financialdata.domain.DartStatementsResult
import labs.ranikun.finance.financialdata.domain.DartToolStatus
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * 합성 fixture(실제 기업 아님). 종목 900001 / 고유번호 99000001 은 테스트 전용 가상 코드다.
 * 실제 DART 호출은 하지 않는다. 키 발급 후 실제 원자료 검증은 NOT_RUN으로 남긴다.
 *
 * 값(단위 KRW):
 * - 2025 Q3(11014): 매출 1,100,000 / 영업이익 110,000 → 영업이익률 10.00%
 * - 2025 H1(11012): 매출 1,000,000 / 영업이익 100,000 → QoQ 매출 10.00%, 영업이익 10.00%
 * - 2024 Q3(11014): 매출 1,000,000 / 영업이익 80,000 → YoY 매출 10.00%, 영업이익 37.50%
 */
class CountingDartGateway(
    private val replies: Map<String, DartStatementsResult>,
) : DartStatementsGateway {
    var calls = 0
        private set

    override fun fetchStatements(corpCode: String, bsnsYear: Int, reprtCode: String, fsDiv: String): DartStatementsResult {
        calls++
        return replies["$bsnsYear|$reprtCode"] ?: DartStatementsResult.Failed(DartToolStatus.NO_DATA)
    }
}

object DartEarningsFixtures {
    const val STOCK_CODE = "900001"
    const val RCEPT_NO = "20251114000001"

    private val clock = Clock.fixed(Instant.parse("2026-12-07T00:00:00Z"), ZoneOffset.UTC)

    fun okReplies(): Map<String, DartStatementsResult> = mapOf(
        "2025|11014" to ok(revenue = "1,100,000", operatingProfit = "110,000"),
        "2025|11012" to ok(revenue = "1,000,000", operatingProfit = "100,000"),
        "2024|11014" to ok(revenue = "1,000,000", operatingProfit = "80,000"),
    )

    fun ok(revenue: String, operatingProfit: String?): DartStatementsResult.Ok {
        val rows = buildList {
            add(row("ifrs-full_Revenue", "매출액", revenue))
            if (operatingProfit != null) add(row("dart_OperatingIncomeLoss", "영업이익", operatingProfit))
        }
        return DartStatementsResult.Ok(rceptNo = RCEPT_NO, currency = "KRW", rows = rows)
    }

    private fun row(accountId: String, name: String, amount: String) = DartAccountRow(
        rceptNo = RCEPT_NO,
        sjDiv = "IS",
        accountId = accountId,
        thstrmName = name,
        thstrmAmount = amount,
        thstrmAddAmount = null,
        currency = "KRW",
    )

    fun tool(gateway: DartStatementsGateway): DartEarningsTool = DartEarningsTool(
        gateway = gateway,
        companyCodes = DartCompanyCodeMap(mapOf(STOCK_CODE to "99000001")),
        clock = clock,
    )
}
