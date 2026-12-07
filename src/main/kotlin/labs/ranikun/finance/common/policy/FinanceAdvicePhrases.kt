package labs.ranikun.finance.common.policy

/**
 * 투자 권유·가격 전망 표현의 공통 어휘. 금융 생성 결과 검증기들이 이 목록을 함께 쓴다(복사 금지).
 * 새 금지어는 여기에만 추가한다. 검증기별 추가 어휘는 각 검증기가 따로 붙인다.
 */
object FinanceAdvicePhrases {
    /** 한국어 권유·전망 표현. 정규식 alternation 조각이다. */
    const val KOREAN =
        "매수|매도|보유|추천|투자|비중|목표가|목표 주가|주가|전망|오를 것|내릴 것|저평가|고평가|" +
            "사세요|파세요|담으세요|사야|팔아야|손절|유망|수익 보장"

    /** 영문 권유 표현(대소문자 무시로 사용). */
    const val ENGLISH = "buy|sell|recommend|target price|stop.?loss"
}
