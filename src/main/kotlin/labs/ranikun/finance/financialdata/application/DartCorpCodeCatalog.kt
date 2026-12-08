package labs.ranikun.finance.financialdata.application

import java.text.Normalizer

/** DART corpCode.xml에서 추린 상장사 1건. 종목코드 6자리, 고유번호 8자리. */
data class DartCorpCodeEntry(val stockCode: String, val corpCode: String, val corpName: String)

/**
 * 회사명 비교용 정규화. NFKC + 소문자 + 법인 표기(㈜·(주)·주식회사) 제거 + 공백·기호 제거.
 * 질문 파서와 사전 적재가 같은 규칙을 써야 같은 이름이 같은 값으로 만나므로 한 곳에 둔다.
 */
object DartCompanyNameNormalizer {
    private val LEGAL_FORM = Regex("\\(주\\)|주식회사")

    fun normalize(raw: String): String {
        val folded = Normalizer.normalize(raw, Normalizer.Form.NFKC).lowercase()
        return LEGAL_FORM.replace(folded, "").filter { it.isLetterOrDigit() }
    }
}

/**
 * 상장사 사전. 종목코드 → 고유번호 매핑과 회사명 → 종목코드 검색을 함께 제공한다.
 * 파일이 비어 있으면(헤더만) 사전이 비어 모든 조회가 UNKNOWN_COMPANY 또는 NO_COMPANY로 끝난다. 추측하지 않는다.
 */
class DartCorpCodeCatalog private constructor(private val entries: List<DartCorpCodeEntry>) {
    private val byStockCode: Map<String, DartCorpCodeEntry> = entries.associateBy { it.stockCode }
    private val byNormalizedName: Map<String, List<DartCorpCodeEntry>> =
        entries.groupBy { DartCompanyNameNormalizer.normalize(it.corpName) }

    val size: Int get() = entries.size

    fun findByStockCode(stockCode: String): DartCorpCodeEntry? = byStockCode[stockCode]

    /** 정규화 일치 후보. 같은 이름이 여러 종목에 있으면 여러 건을 돌려주며, 호출자가 모호로 처리한다. */
    fun findByName(name: String): List<DartCorpCodeEntry> {
        val key = DartCompanyNameNormalizer.normalize(name)
        if (key.isEmpty()) return emptyList()
        return byNormalizedName[key].orEmpty()
    }

    fun companyCodeMap(): DartCompanyCodeMap =
        DartCompanyCodeMap(entries.associate { it.stockCode to it.corpCode })

    companion object {
        const val RESOURCE_PATH = "finance/dart/corp-codes.tsv"
        const val HEADER = "stock_code\tcorp_code\tcorp_name"

        private val STOCK_CODE = Regex("\\d{6}")
        private val CORP_CODE = Regex("\\d{8}")

        val EMPTY: DartCorpCodeCatalog = DartCorpCodeCatalog(emptyList())

        /**
         * TSV 텍스트를 읽는다. 형식이 틀리면 예외로 기동을 멈춘다. 잘못된 고유번호는 엉뚱한 회사 실적을 보여주므로
         * 조용히 건너뛰지 않는다.
         */
        fun parse(text: String): DartCorpCodeCatalog {
            val lines = text.lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }
            if (lines.isEmpty()) return EMPTY
            require(lines.first() == HEADER) { "회사 사전 헤더 형식 오류" }

            val seen = HashSet<String>()
            val entries = lines.drop(1).mapIndexed { index, line ->
                val lineNo = index + 2
                val cols = line.split('\t')
                require(cols.size == 3) { "회사 사전 ${lineNo}행: 열 개수 오류" }
                val stock = cols[0].trim()
                val corp = cols[1].trim()
                val name = cols[2].trim()
                require(STOCK_CODE.matches(stock)) { "회사 사전 ${lineNo}행: 종목코드 형식 오류" }
                require(CORP_CODE.matches(corp)) { "회사 사전 ${lineNo}행: 고유번호 형식 오류" }
                require(name.isNotEmpty() && DartCompanyNameNormalizer.normalize(name).isNotEmpty()) {
                    "회사 사전 ${lineNo}행: 회사명 없음"
                }
                require(seen.add(stock)) { "회사 사전 ${lineNo}행: 종목코드 중복" }
                DartCorpCodeEntry(stock, corp, name)
            }
            return DartCorpCodeCatalog(entries)
        }

        /** 클래스패스 리소스를 읽는다. 리소스가 없으면 예외다(커밋된 파일이 있어야 한다). */
        fun loadFromClasspath(): DartCorpCodeCatalog {
            val stream = DartCorpCodeCatalog::class.java.classLoader.getResourceAsStream(RESOURCE_PATH)
                ?: error("회사 사전 리소스가 없습니다: $RESOURCE_PATH")
            return stream.use { parse(it.readBytes().toString(Charsets.UTF_8)) }
        }
    }
}
