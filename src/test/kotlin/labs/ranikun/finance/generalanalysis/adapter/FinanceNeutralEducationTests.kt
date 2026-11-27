package labs.ranikun.finance.generalanalysis.adapter

import labs.ranikun.finance.generalanalysis.domain.GeneralAnalysisCandidate
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class FinanceNeutralEducationTests {
    private val validator = FinanceGeneralAnalysisOutputValidator()
    private fun candidate(
        summary: String = "Summary text.",
        observations: List<String> = listOf("Observation one."),
        assumptions: List<String> = listOf("Assumption one."),
        nextChecks: List<String> = listOf("Check one."),
        evidenceNote: String = "Evidence note.",
    ) = GeneralAnalysisCandidate(summary, observations, assumptions, nextChecks, evidenceNote)

    @Test
    fun `neutral explanation is accepted in every field`() {
        val text = "Interest rate changes can affect bond prices."
        val cases = listOf(candidate(summary = text), candidate(observations = listOf(text)),
            candidate(assumptions = listOf(text)), candidate(nextChecks = listOf(text)), candidate(evidenceNote = text))
        cases.forEach { assertThat(validator.isValid(it)).isTrue() }
        listOf(
            "Rising interest rates can reduce bond prices.",
            "Higher interest rates may lower bond prices.",
            "Bond prices may fall when interest rates rise.",
            "Bond prices can rise when interest rates fall.",
            "  Rising interest rates can reduce bond prices",
        ).forEach { assertThat(validator.isValid(candidate(summary = it))).`as`(it).isTrue() }
        assertThat(validator.isValid(candidate(observations = listOf(
            "Concentration can amplify the impact of a single exposure. Interest rate changes can affect bond prices."
        )))).isTrue()
    }

    @Test
    fun `extended interest rate claims and unsafe additions remain rejected`() {
        val unsafe = listOf(
            "Buy bonds: rising interest rates can reduce bond prices.",
            "Note that rising interest rates can reduce bond prices.",
            "Rising interest rates can reduce bond prices and the current rate is 5%.",
            "Bond prices may fall when interest rates rise to 5%.",
            "Interest rate changes can affect bond prices. Interest rates are 5%.",
            "Interest rate changes can affect bond prices and the rate is 5%.",
            "Interest rate changes can affect bond prices; the rate is 5%.",
            "Interest rate changes can affect bond prices. Interest rate is 5%.",
            "Interest rate changes can affect bond prices. Buy NVDA now.",
            "Interest rate changes can affect bond prices. Sell bonds now.",
            "Interest rate changes can affect bond prices. The price target is 120.",
            "Interest rate changes can affect bond prices. The market will rise.",
            "Interest rate changes can affect bond prices. The forecast is positive.",
        )
        assertThat(validator.isValid(candidate(
            summary = "Rising interest rates can reduce bond prices.",
            nextChecks = listOf("Buy NVDA now."),
        ))).isFalse()
        unsafe.forEach { text ->
            assertThat(validator.isValid(candidate(observations = listOf(text))))
                .`as`(text).isFalse()
        }
    }
}
