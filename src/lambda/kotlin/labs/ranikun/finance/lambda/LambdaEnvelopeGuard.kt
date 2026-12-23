package labs.ranikun.finance.lambda

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * Lambda 입구에서 신원 봉투 헤더가 모호한지 본다(RPL-645).
 *
 * 라이브러리는 대소문자만 다른 헤더를 하나로 합칠 수 있어, 합치기 전 이벤트 원본을 본다.
 * 같은 봉투 헤더가 대소문자 변형으로 여럿 있거나, 한 헤더에 값이 여럿 있거나,
 * headers 와 multiValueHeaders 의 값이 다르면 모호하다고 보고 핸들러가 업무 코드 전에 거절한다.
 * 이벤트를 해석할 수 없어도 거절하는 쪽(닫힌 상태)으로 간다.
 */
object LambdaEnvelopeGuard {

    private val mapper = JsonMapper.builder().build()
    private const val ENVELOPE_PREFIX = "x-finance-"

    fun isAmbiguous(event: ByteArray): Boolean {
        val root = runCatching { mapper.readTree(event) }.getOrNull() ?: return true
        val single = envelopeValues(root.get("headers")) ?: return true
        val multi = envelopeValues(root.get("multiValueHeaders")) ?: return true
        if (multi.any { (_, values) -> values.size > 1 }) return true
        if (single.keys != multi.keys) return true
        return single.any { (name, values) -> multi[name]?.singleOrNull() != values.singleOrNull() }
    }

    /** 봉투 헤더만 소문자 이름으로 모은다. 같은 맵 안에서 대소문자 변형이 겹치면 null(모호). */
    private fun envelopeValues(node: JsonNode?): Map<String, List<String>>? {
        if (node == null || node.isNull) return emptyMap()
        if (!node.isObject) return null
        val collected = LinkedHashMap<String, List<String>>()
        for (entry in node.properties()) {
            val name = entry.key.lowercase()
            if (!name.startsWith(ENVELOPE_PREFIX)) continue
            if (collected.containsKey(name)) return null
            val value = entry.value
            val values = if (value.isArray) (0 until value.size()).map { value.get(it).asString() }
            else listOf(value.asString())
            collected[name] = values
        }
        return collected
    }

    /** 거절 응답. 필터가 내는 것과 같은 코드와 메시지를 쓴다. */
    const val REJECT_BODY = "{\"code\":\"untrusted_finance_context\",\"message\":\"The request could not be trusted.\"}"

    fun rejectResponse(): ByteArray = mapper.writeValueAsBytes(
        mapOf(
            "statusCode" to 403,
            "headers" to mapOf("Content-Type" to "application/json"),
            "body" to REJECT_BODY,
            "isBase64Encoded" to false,
        ),
    )
}
