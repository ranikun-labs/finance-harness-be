package labs.ranikun.finance.financialdata.adapter

import labs.ranikun.finance.financialdata.application.DartStatementsGateway
import labs.ranikun.finance.financialdata.domain.DartAccountRow
import labs.ranikun.finance.financialdata.domain.DartStatementsResult
import labs.ranikun.finance.financialdata.domain.DartToolStatus
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration

data class DartHttpReply(val httpStatus: Int, val body: String)

/**
 * DART OpenAPI 단건 계정 조회(fnlttSinglAcntAll) 어댑터.
 * - crtfc_key는 URL 쿼리에 들어가므로 예외·로그·toString에 노출하지 않는다.
 * - 원문 응답은 파싱 후 버리고 DartStatementsResult만 밖으로 낸다.
 */
class DartOpenApiGateway(
    private val apiKey: String,
    private val fetch: (URI) -> DartHttpReply = ::sendWithJdkClient,
    private val mapper: JsonMapper = JsonMapper.builder().build(),
) : DartStatementsGateway {

    override fun fetchStatements(corpCode: String, bsnsYear: Int, reprtCode: String, fsDiv: String): DartStatementsResult {
        if (apiKey.isBlank()) return DartStatementsResult.Failed(DartToolStatus.KEY_ERROR)
        val uri = buildUri(corpCode, bsnsYear, reprtCode, fsDiv)
        val reply = try {
            fetch(uri)
        } catch (_: Exception) {
            // 전송 예외 메시지에는 URL(키 포함) 가능성이 있어 버린다.
            return DartStatementsResult.Failed(DartToolStatus.UPSTREAM_ERROR)
        }
        if (reply.httpStatus != HTTP_OK) return DartStatementsResult.Failed(DartToolStatus.UPSTREAM_ERROR)
        return parseDartBody(reply.body, mapper)
    }

    internal fun buildUri(corpCode: String, bsnsYear: Int, reprtCode: String, fsDiv: String): URI {
        val query = listOf(
            "crtfc_key" to apiKey,
            "corp_code" to corpCode,
            "bsns_year" to bsnsYear.toString(),
            "reprt_code" to reprtCode,
            "fs_div" to fsDiv,
        ).joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
        return URI.create("$BASE_URL?$query")
    }

    override fun toString(): String = "DartOpenApiGateway(apiKey=***)"

    private fun enc(value: String): String = URLEncoder.encode(value, UTF_8)

    private companion object {
        const val BASE_URL = "https://opendart.fss.or.kr/api/fnlttSinglAcntAll.json"
        const val HTTP_OK = 200
    }
}

/** DART 응답 본문을 상태 코드 기준으로 분류한다. status 문자열 외의 원문은 노출하지 않는다. */
internal fun parseDartBody(body: String, mapper: JsonMapper): DartStatementsResult {
    val parsed: JsonNode? = try {
        mapper.readTree(body)
    } catch (_: Exception) {
        null
    }
    if (parsed == null || !parsed.isObject) return DartStatementsResult.Failed(DartToolStatus.UPSTREAM_ERROR)
    val root: JsonNode = parsed

    val code = root.textOrNull("status") ?: return DartStatementsResult.Failed(DartToolStatus.UPSTREAM_ERROR)
    when (code) {
        "000" -> Unit
        "013" -> return DartStatementsResult.Failed(DartToolStatus.NO_DATA)
        "010", "011", "012", "901" -> return DartStatementsResult.Failed(DartToolStatus.KEY_ERROR)
        "020", "021" -> return DartStatementsResult.Failed(DartToolStatus.LIMIT_EXCEEDED)
        "100" -> return DartStatementsResult.Failed(DartToolStatus.INVALID_REQUEST)
        "800" -> return DartStatementsResult.Failed(DartToolStatus.UPSTREAM_MAINTENANCE)
        else -> return DartStatementsResult.Failed(DartToolStatus.UPSTREAM_ERROR)
    }

    val list = root.get("list")
    if (list == null || !list.isArray) return DartStatementsResult.Failed(DartToolStatus.UPSTREAM_ERROR)
    val rows = ArrayList<DartAccountRow>(list.size())
    for (index in 0 until list.size()) {
        val node = list.get(index)
        rows.add(
            DartAccountRow(
                rceptNo = node.textOrNull("rcept_no"),
                sjDiv = node.textOrNull("sj_div"),
                accountId = node.textOrNull("account_id"),
                thstrmName = node.textOrNull("thstrm_nm"),
                thstrmAmount = node.textOrNull("thstrm_amount"),
                thstrmAddAmount = node.textOrNull("thstrm_add_amount"),
                currency = node.textOrNull("currency"),
            ),
        )
    }
    if (rows.isEmpty()) return DartStatementsResult.Failed(DartToolStatus.NO_DATA)
    val rceptNo = rows.map { it.rceptNo }.firstOrNull { !it.isNullOrBlank() }
    val currency = rows.map { it.currency }.firstOrNull { !it.isNullOrBlank() }
    return DartStatementsResult.Ok(rceptNo = rceptNo, currency = currency, rows = rows)
}

private fun JsonNode.textOrNull(key: String): String? {
    val node = get(key) ?: return null
    return if (node.isString) node.stringValue() else null
}

private val httpClient: HttpClient = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(5))
    .build()

private const val MAX_RESPONSE_CHARS = 2_000_000

internal fun sendWithJdkClient(uri: URI): DartHttpReply {
    val request = HttpRequest.newBuilder(uri)
        .timeout(Duration.ofSeconds(15))
        .header("Accept", "application/json")
        .GET()
        .build()
    val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(UTF_8))
    val body = response.body()
    if (body.length > MAX_RESPONSE_CHARS) return DartHttpReply(response.statusCode(), "")
    return DartHttpReply(response.statusCode(), body)
}
