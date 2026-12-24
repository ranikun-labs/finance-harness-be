package labs.ranikun.finance.lambda

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Lambda 입구에서 신원 봉투 헤더가 모호한지 판정하는 시험(RPL-645). Docker 없이 실행된다.
 * 라이브러리는 대소문자만 다른 헤더를 하나로 합칠 수 있으므로, 합치기 전 이벤트 원본을 본다.
 */
class LambdaEnvelopeGuardTest {

    private val subject = "bGFtYmRhLXVzZXItYQ"

    @Test
    fun consistentSingleEnvelopeHeaderIsNotAmbiguous() {
        val event = """
            {"headers":{"X-Finance-Subject":"$subject"},
             "multiValueHeaders":{"X-Finance-Subject":["$subject"]}}
        """.trimIndent()
        assertThat(LambdaEnvelopeGuard.isAmbiguous(event.toByteArray())).isFalse()
    }

    @Test
    fun caseVariantsOfTheSameEnvelopeHeaderAreAmbiguous() {
        val event = """
            {"multiValueHeaders":{"X-Finance-Subject":["$subject"],"x-finance-subject":["$subject"]}}
        """.trimIndent()
        assertThat(LambdaEnvelopeGuard.isAmbiguous(event.toByteArray())).isTrue()
    }

    @Test
    fun aRepeatedValueOfTheEnvelopeHeaderIsAmbiguous() {
        val event = """
            {"multiValueHeaders":{"X-Finance-Subject":["$subject","other-subject"]}}
        """.trimIndent()
        assertThat(LambdaEnvelopeGuard.isAmbiguous(event.toByteArray())).isTrue()
    }

    @Test
    fun differentValuesInHeadersAndMultiValueHeadersAreAmbiguous() {
        val event = """
            {"headers":{"X-Finance-Subject":"$subject"},
             "multiValueHeaders":{"X-Finance-Subject":["other-subject"]}}
        """.trimIndent()
        assertThat(LambdaEnvelopeGuard.isAmbiguous(event.toByteArray())).isTrue()
    }

    @Test
    fun repeatedOrdinaryHeadersAreNotTheEnvelopeAndDoNotTriggerTheGuard() {
        val event = """
            {"multiValueHeaders":{"Accept":["a/b"],"accept":["c/d"]}}
        """.trimIndent()
        assertThat(LambdaEnvelopeGuard.isAmbiguous(event.toByteArray())).isFalse()
    }
}
