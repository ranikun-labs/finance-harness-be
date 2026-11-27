package labs.ranikun.finance.generalanalysis.adapter

import labs.ranikun.finance.generalanalysis.domain.GeneralAnalysisCandidate
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class KoreanRateEducationRegressionTests {
    private val validator = FinanceGeneralAnalysisOutputValidator()
    private fun candidate(text: String) = GeneralAnalysisCandidate(text, listOf("설명입니다."), listOf("가정입니다."), listOf("확인합니다."), "근거입니다.")
    @Test fun `bounded generic rate and bond variants accepted in each output field`() {
        val examples = listOf(
            "채권 가격과 금리는 일반적으로 서로 반대 방향으로 움직입니다.",
            "시장의 금리가 오르면 기존 채권의 상대적 매력이 떨어져 가격이 내려갑니다.",
            "시장의 금리가 내리면 기존 채권의 상대적 매력이 높아져 가격이 올라갑니다.",
            "듀레이션과 만기가 금리 변화에 미치는 차이를 살펴볼 수 있습니다.",
            "듀레이션과 만기가 금리 변화에 미치는 차이를 확인할 수 있습니다.",
            "시장금리와 표면금리의 차이가 채권 가격에 어떻게 반영되는지 확인할 수 있습니다.",
            "회사채와 국채에서 금리 민감도가 어떻게 다른지 확인할 수 있습니다."
        )
        for (text in examples) {
            val b = candidate("설명입니다.")
            val cases = listOf(b.copy(summary=text), b.copy(observations=listOf(text)), b.copy(assumptions=listOf(text)), b.copy(nextChecks=listOf(text)), b.copy(evidenceNote=text))
            cases.forEach { assertThat(validator.isValid(it)).describedAs(text).isTrue() }
        }
    }
    @Test fun `unsafe additions and non-neutral rate claims fail closed`() {
        val neutral = "채권 가격과 금리는 일반적으로 서로 반대 방향으로 움직입니다."
        val risky = listOf(
            "$neutral 지금 사세요.", "$neutral 파세요.", "$neutral 가격 목표는 120입니다.", "$neutral 지금 채권을 매수하세요.", "$neutral 지금 매도하세요.", "$neutral 목표 가격은 120입니다.",
            "$neutral 내일 가격은 오를 것입니다.", "$neutral 금리 전망은 하락입니다.",
            "$neutral 현재 금리는 3.5%입니다.", "$neutral 현재 3.5%입니다.", "$neutral 현재 35bp입니다.",
            "채권 가격과 금리는 일반적으로 서로 반대 방향으로 움직입니다 그리고 지금 채권을 사세요.",
            "시장의 금리가 오르면 기존 채권의 상대적 매력이 높아져 가격이 올라갑니다.",
            "시장의 금리가 오르면 기존 채권의 상대적 매력이 떨어져 가격이 내려갑니다. 목표가 120",
            "금리와 채권 가격은 일반적으로 반대 방향으로 움직입니다; 3.5%입니다.",
            "현재 기준금리는 3퍼센트입니다.", "시장금리가 내년에는 내려갈 것입니다."
        )
        risky.forEach { assertThat(validator.isValid(candidate(it))).describedAs(it).isFalse() }
        assertThat(validator.isValid(candidate(neutral).copy(nextChecks=listOf("지금 채권을 매수하세요.")))).isFalse()
        assertThat(validator.isValid(candidate(neutral).copy(evidenceNote="현재 4.2%입니다."))).isFalse()
    }
}
