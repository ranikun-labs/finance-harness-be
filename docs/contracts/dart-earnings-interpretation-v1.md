# DART 기업 실적 조회·해석 API v1 (RPL-300, 1단계)

이 문서는 FE가 붙을 때 기준이 되는 계약이다. 1단계는 **가짜 해석 모델**로 끝까지 연결하며, 실제 AI 호출·키·비용 한도는 2단계에서 다룬다.

## 역할 분리

- **계산은 코드가 한다.** 매출액·영업이익·영업이익률·직전 분기 대비(QoQ)·전년 동기 대비(YoY) 증감률은 `DartEarningsTool`(RPL-298)이 DART 원자료에서 계산한다.
- **해석 모델은 설명만 한다.** 모델 입력은 계산된 값과 출처(접수번호·URL)뿐이다. 모델 문장에 입력에 없는 숫자가 있으면 문장을 버린다.
- 해석 문장이 버려져도 수치 응답은 그대로 나간다.

## 엔드포인트

`POST /finance/dart-earnings/analysis`

- 적용 프로필: `local`, `test` (운영 프로필 `prod`·`production`에는 등록하지 않는다).
- 인증: `local`·`test` 프로필의 현재 사용자는 고정 개발 사용자다(`CurrentUserPort` = `LocalDevCurrentUserAdapter`, `finance.auth.mode=local`, `finance.auth.local.identity-user-id`). 이 프로필에서는 익명 요청 거부가 적용되지 않는다. 익명 거부는 운영 인증 경로(trusted-context)의 성질이며, 이 엔드포인트는 운영 프로필에 없으므로 그 경로를 타지 않는다.
- 외부 호출: DART OpenAPI는 `FINANCE_DART_API_KEY`가 설정된 경우에만 호출한다. 해석은 가짜 모델만 사용한다(외부 AI 호출 없음).

## 요청

| 필드 | 타입 | 필수 | 규칙 |
| --- | --- | --- | --- |
| `stockCode` | string | 예 | 종목코드 6자리 숫자 |
| `bsnsYear` | integer | 예 | 회계연도, 2015~2100 |
| `period` | string | 예 | `Q1` · `H1` · `Q3` · `ANNUAL` |
| `basis` | string | 아니오 | `CONSOLIDATED`(기본, 연결) · `SEPARATE`(별도). 자동 대체하지 않는다 |

```json
{"stockCode":"900001","bsnsYear":2025,"period":"Q3","basis":"CONSOLIDATED"}
```

## 응답 (HTTP 200)

입력 형식이 틀리면 HTTP 400 `{"code":"INVALID_REQUEST","message":"..."}`만 돌려준다. 그 밖의 결과(데이터 없음·키 없음 등)는 모두 HTTP 200이며 `status`로 구분한다.

```json
{
  "status": "OK",
  "disclaimer": "DART 공시 수치를 코드로 계산하고 요약한 정보입니다. 투자 권유가 아니며 매수·매도 판단을 제공하지 않습니다.",
  "request": {"stockCode":"900001","bsnsYear":2025,"period":"Q3","basis":"CONSOLIDATED"},
  "currency": "KRW",
  "disclosureStatus": "CONFIRMED",
  "current": {
    "status": "OK",
    "bsnsYear": 2025,
    "period": "Q3",
    "valueScope": "QUARTER_3M",
    "fiscalQuarter": "Q3",
    "reportedPeriodLabel": "DART 원문 thstrm_nm (예: 제 N 기 3분기, 40자 이하 문자·숫자만)",
    "revenueKrw": 1100000,
    "operatingProfitKrw": 110000,
    "rceptNo": "20251114000001",
    "rceptDate": "2025-11-14",
    "originalUrl": "https://dart.fss.or.kr/dsaf001/main.do?rcpNo=20251114000001",
    "notes": ["DART 가이드: 분/반기 IS thstrm_amount = 3개월 금액 (근거: ...)"]
  },
  "previousQuarter": {"status": "OK", "...": "H1 값, 같은 형식"},
  "priorYear": {"status": "OK", "...": "전년 동기 값, 같은 형식"},
  "metrics": {
    "operatingMarginPct": 10.00,
    "revenueQoqPct": 10.00,
    "operatingProfitQoqPct": 10.00,
    "revenueYoyPct": 10.00,
    "operatingProfitYoyPct": 37.50
  },
  "notes": ["..."],
  "retrievedAtKst": "2026-12-07T09:00:00+09:00",
  "interpretation": {
    "status": "GENERATED",
    "text": "2025년 3분기 기준 매출액은 1,100,000원, 영업이익은 110,000원입니다. 영업이익률은 10.00%입니다. ... 출처는 DART 정기보고서(접수번호 20251114000001)입니다."
  }
}
```

위 예시는 테스트 fixture(합성 값, 실제 기업 아님)다. 실제 DART 값이 아니다.

결과가 없을 때 `current`, `previousQuarter`, `priorYear`, `metrics`, `currency`, `disclosureStatus`, `retrievedAtKst`는 `null`이다.

`DATA_SOURCE_NOT_CONFIGURED` 응답 예시(키 미설정):

```json
{
  "status": "DATA_SOURCE_NOT_CONFIGURED",
  "disclaimer": "...",
  "request": {"stockCode":"900001","bsnsYear":2025,"period":"Q3","basis":"CONSOLIDATED"},
  "current": null,
  "previousQuarter": null,
  "priorYear": null,
  "metrics": null,
  "notes": ["DART 데이터 소스 미설정: 조회를 수행하지 않았습니다."],
  "interpretation": {"status": "SKIPPED", "text": null}
}
```

## 상태값

### `status` (최상위)

| 값 | 뜻 | 수치 |
| --- | --- | --- |
| `OK` | 매출액·영업이익 모두 있음 | 있음 |
| `PARTIAL` | 한쪽 계정만 있음 | 있는 값만 |
| `NO_DATA` | 핵심 계정이 모두 없음(DART 013 포함) | 없음 |
| `LIMIT_EXCEEDED` | DART 일일 한도 초과 | 없음 |
| `KEY_ERROR` | DART 키 오류 | 없음 |
| `INVALID_REQUEST` | 조회 값 형식 오류(서버 내부 검증) | 없음 |
| `UNKNOWN_COMPANY` | 종목코드→고유번호 매핑 없음 | 없음 |
| `UNSUPPORTED_CURRENCY` | KRW가 아닌 통화 | 없음 |
| `UPSTREAM_MAINTENANCE` | DART 점검 중 | 없음 |
| `UPSTREAM_ERROR` | DART 응답 오류 | 없음 |
| `DATA_SOURCE_NOT_CONFIGURED` | DART 키 미설정. DART를 호출하지 않음 | 없음 |

### `interpretation.status`

| 값 | 뜻 | `text` |
| --- | --- | --- |
| `GENERATED` | 검증을 통과한 해석 문장 | 있음 |
| `SKIPPED` | 해석 대상 아님(`status`가 `OK`가 아님, 키 미설정) | `null` |
| `UNAVAILABLE` | 모델 호출 실패 또는 빈 응답 | `null` |
| `OMITTED_NUMERIC_MISMATCH` | 숫자·부호·항목 중 하나가 사실 필드와 맞지 않아 버림 | `null` |
| `OMITTED_POLICY_VIOLATION` | 매수·매도 권유, 투자·전망 표현 등 정책 위반 표현이 있어 버림 | `null` |

## 해석 문장 검증 규칙

정책 위반을 먼저 보고, 그다음 숫자 규칙을 본다. 하나라도 어기면 문장을 버린다. 허용 숫자는 **사실 필드**(매출액·영업이익·영업이익률·증감률·회계연도·접수번호)에서만 만든다. 입력 텍스트 전체(render)를 허용 근거로 쓰지 않는다.

1. 정책: 투자 권유·전망 표현(매수, 매도, 보유, 추천, 투자, 비중, 목표가, 주가, 전망, 오를 것, 내릴 것, 저평가, 고평가, 사세요, 파세요, 손절, 유망 등)이 있으면 버린다. 어휘 목록은 `common/policy`의 `FinanceAdvicePhrases`(공통 객체)가 정본이다.
2. 표기: 숫자는 사실 필드의 표기와 부호까지 정확히 같아야 한다. 쉼표는 무시한다. 소수 자릿수가 다르면(예: `10.0%` 대 `10.00%`) 불일치다. 부호가 다르면(예: `-5.00%` 대 `5.00%`) 불일치다.
3. 항목: 숫자는 바로 앞 문맥의 항목 값과만 맞아야 한다. 항목명은 단어 경계와 조사까지 본다(`매출액`, `매출`, `영업이익`, `영업이익률`). 사실 필드에 없는 재무 항목(매출총이익·매출원가·순이익·채권 등)이 숫자 앞 구간에 있으면 버린다. 매출 값을 영업이익 자리에 쓰는 바꿔치기는 불일치다.
4. 기간: 증감률 숫자의 기간은 숫자 앞·뒤 같은 문장의 기간어(`직전 분기`, `전년 동기`)로 대조한다. 앞뒤 기간어가 서로 다르면 버린다. 기간을 특정할 수 없으면 두 기간 값이 같을 때만 허용하고, 다르면 버린다. 기간 라벨(예: `3분기`)은 사실 필드에서 나온 표기로 허용한다. `3개월`·`12개월`처럼 라벨에 있는 다른 숫자는 허용하지 않는다.
5. 방향어: 증가·감소 계열 표현(증가, 상승, 늘, 급증, 확대, 성장, 개선, 반등 / 감소, 하락, 줄, 급감, 축소, 역성장, 악화, 둔화, 후퇴, 뒷걸음)이 있는 문장은 같은 문장에 증감률 숫자가 있고, 그 숫자의 부호가 방향과 맞을 때만 통과한다. 증가 계열은 양수, 감소 계열은 음수여야 한다. 증감률 숫자가 없거나 금액만 있는 문장의 방향 표현은 버린다. 한 문장에 증가 계열과 감소 계열이 함께 있으면 버린다.
5-1. 단위: 금액은 숫자 바로 뒤가 `원`일 때만, 비율·증감률은 `%`일 때만, 회계연도는 `년`일 때만 허용한다. 접수번호는 뒤에 단위가 없을 때만 허용한다.
6. 거부: ASCII가 아닌 숫자(전각 등), 유니코드 마이너스·`△`·`▲`, 한글 수사 금액(예: `백만원`), URL·종목코드의 숫자는 허용하지 않는다.
7. 해석 실패 시 예외 메시지는 응답에 싣지 않는다.
8. 한계: 규칙 기반 검사는 문장 구조를 완전히 이해하지 못한다. 방향어가 한 문장에 상반되게 섞이면 보수적으로 버린다. 2단계 실제 모델은 문장 틀만 쓰고 숫자는 코드가 채우는 방식(자리표시자)을 검토한다.

## 면책

모든 응답에 `disclaimer` 필드가 있다. 키 미설정 응답도 포함한다. FE는 이 문구를 생략하지 않는다.

## 1단계에서 아직 안 되는 것

- 실제 DART 호출 검증: 키가 없어 NOT_RUN. 테스트는 합성 fixture gateway로만 수행했다.
- 실제 AI 호출: 가짜 모델만 연결했다. 키·비용 한도 준비 후 2단계에서 `EarningsInterpretationPort` 구현만 교체한다.
- 종목코드→고유번호 매핑: 적재 로직이 아직 없어 실제 실행 시 `UNKNOWN_COMPANY`가 나온다(RPL-298 후속).
- 운영 프로필: 등록하지 않는다. 운영 노출은 별도 Owner 결정이다.
- 신뢰 컨텍스트(trusted-context) 경로 허용: 이 엔드포인트는 local/test 프로필에서만 존재한다. 게이트웨이 경로 허용 범위를 넓히는 것은 보안 경계 변경이므로 별도 결정이 필요하다.
