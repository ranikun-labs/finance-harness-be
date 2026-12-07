# DART 기업 실적 조회·해석 API v1 (RPL-300, 1단계)

이 문서는 FE가 붙을 때 기준이 되는 계약이다. 1단계는 **가짜 해석 모델**로 끝까지 연결하며, 실제 AI 호출·키·비용 한도는 2단계에서 다룬다.

## 역할 분리

- **계산은 코드가 한다.** 매출액·영업이익·영업이익률·직전 분기 대비(QoQ)·전년 동기 대비(YoY) 증감률은 `DartEarningsTool`(RPL-298)이 DART 원자료에서 계산한다.
- **해석 모델은 문장 틀만 고른다.** 모델은 코드가 정의한 문장 틀 ID 목록만 고른다. 모델이 자유 문장을 쓰는 경로는 없다. 숫자·단위·기간·방향어는 모두 코드가 사실 값으로 채운다(아래 "해석 문장 생성 규칙").
- 해석 문장이 버려져도 수치 응답은 그대로 나간다.

## 엔드포인트

`POST /finance/dart-earnings/analysis`

- 적용 프로필: `local`, `test`, `dev` (운영 프로필 `prod`·`production`에는 등록하지 않는다. `prod`와 함께 켜져도 등록하지 않는다).
- 인증:
  - `local`·`test` 프로필의 현재 사용자는 고정 개발 사용자다(`CurrentUserPort` = `LocalDevCurrentUserAdapter`, `finance.auth.mode=local`, `finance.auth.local.identity-user-id`). 이 프로필에서는 익명 요청 거부가 적용되지 않는다.
  - `dev` 프로필의 현재 사용자는 신뢰 컨텍스트(Gateway envelope)가 준 사용자다(`TrustedContextCurrentUserAdapter`, `finance.auth.mode=trusted-context`). envelope이 없거나 검증에 실패하면 필터가 403 `untrusted_finance_context`로 거부하고 컨트롤러에 도달하지 않는다. 경로 허용 범위는 `docs/contracts/finance-trusted-context-v1.md`를 따른다.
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
    "text": "2025년 3분기(3개월) 기준입니다. 매출액은 1,100,000원입니다. 영업이익은 110,000원입니다. 영업이익률은 10.00%입니다. 직전 분기 대비 매출액은 10.00% 증가했습니다. 직전 분기 대비 영업이익은 10.00% 증가했습니다. 전년 동기 대비 매출액은 10.00% 증가했습니다. 전년 동기 대비 영업이익은 37.50% 증가했습니다. 출처는 DART 정기보고서(접수번호 20251114000001)입니다."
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
| `OMITTED_NUMERIC_MISMATCH` | 고른 틀 중 사실 값이 있는 틀이 하나도 없거나, 보고서 기간 표기가 보고서 종류와 모순되어 기간 머리문장을 만들 수 없음 | `null` |
| `OMITTED_POLICY_VIOLATION` | 모델 선택이 허용 목록 밖임(알 수 없는 틀 ID, 중복, 빈 목록) | `null` |

## 해석 문장 생성 규칙

해석 문장은 코드가 소유한 **문장 틀**로만 만든다. 모델은 틀 ID 목록만 고른다. 문장의 모든 글자(숫자·단위·기간·방향어)는 코드가 사실 필드에서 채운다. 자유 문장이 응답에 들어갈 경로가 없다.

1. 모델 출력: 틀 ID 목록(`selectTemplates`)만 받는다. 목록은 중복 없이, 허용 틀 ID만으로 구성한다.
2. 허용 목록 밖이면 `OMITTED_POLICY_VIOLATION`: 알 수 없는 ID, 중복 ID, 빈 목록.
3. 문장 순서는 아래 틀 목록의 정의 순서(고정)다. 모델이 고른 순서는 무시한다. 사실 값이 없는 틀(`null`)은 빼고, 남은 문장을 공백으로 잇는다.
4. 사실 값이 있는 틀이 하나도 없으면 `OMITTED_NUMERIC_MISMATCH`.
5. 기간 머리문장(RPL-327): 틀이 하나라도 선택되면(그리고 4번을 통과하면) 머리문장을 **항상 맨 앞**에 붙인다. 머리문장은 모델이 고르는 틀이 아니다. 형태는 `{회계연도}년 {보고서 기간 표기} 기준입니다.`
   - 보고서 기간 표기는 사실 필드 `valueScope`·`fiscalQuarter`에서 만든다. 보고서 종류(`period`)와 모순되거나 아래 표에 없는 조합이면 표기가 없으므로 **해석 전체를 생략**하고 `OMITTED_NUMERIC_MISMATCH`다(fail-closed).

| `valueScope` | `fiscalQuarter` | 보고서 기간 표기 |
| --- | --- | --- |
| `QUARTER_3M` | `Q1` | `1분기` |
| `QUARTER_3M` | `Q2` | `2분기(3개월)` |
| `QUARTER_3M` | `Q3` | `3분기(3개월)` |
| `ANNUAL_12M` | (없음) | `사업연도(12개월)` |

   - 반기보고서(`H1`)의 손익은 2분기 3개월치다. `반기`라고 쓰면 6개월 누적으로 읽히므로 쓰지 않는다.
   - 위 표에 없는 조합(예: `ANNUAL_12M`인데 `fiscalQuarter`가 있음)은 표기를 만들지 않는다.

6. 증감률 방향어는 코드가 부호로 정한다. 양수는 `증가했습니다`, 음수는 `감소했습니다`(값은 절댓값), 0은 `증감률은 0.00%입니다`로 쓴다. 모델은 방향어를 고를 수 없다.
7. 영업이익 흑자·적자 전환(RPL-327): 영업이익의 기준값과 이번 값이 모두 0이 아니고 부호가 다르거나 둘 다 적자이면, 증감률 대신 고정 틀 문장을 쓴다. 방향어 없이 상태만 쓴다.
   - 흑자 → 적자: `… 영업이익은 적자로 전환했습니다.`
   - 적자 → 흑자: `… 영업이익은 흑자로 전환했습니다.`
   - 적자 → 적자: `… 영업이익은 적자가 이어졌습니다.` (적자 폭의 증감은 말하지 않는다)
   - 두 값이 모두 흑자(양수)이면 증감률 틀이 맡는다. 전환 틀은 빈 문장이다.
   - **0의 처리(RPL-327 F2)**: 0은 흑자도 적자도 아니므로 전환 문장을 만들지 않는다. 기준값 또는 이번 값이 0이면 전환 틀은 생략한다.
   - 영업이익 증감률 문장: 기준값이 양수이고 이번 값이 0 이상일 때 쓴다. 이번 값이 0이면 `… 영업이익은 100.00% 감소했습니다.`처럼 감소로 쓴다. 기준값이 0 이하이면 생략한다(적자 기준의 증감률은 방향을 정할 수 없어 쓰지 않는다).
   - 매출 증감률 문장: 기준값이 양수일 때만 쓴다.
8. 증감·전환·출처 항상 포함(RPL-327 Owner 결정, 2026-12-07): 증감 틀(직전 분기·전년 동기 × 매출·영업이익 증감률), 전환 틀(`OPERATING_PROFIT_QOQ_TURN`·`OPERATING_PROFIT_YOY_TURN`), 출처 틀(`SOURCE_RECEIPT`)은 사실 값이 있으면 **모델 선택과 상관없이 코드가 항상 넣는다.** Owner 결정 "증감·전환 항상 포함"(2026-12-07)과 "항상 넣기"(출처 문장, 2026-12-07)를 따른다. 모델 선택은 금액·이익률 틀에만 영향을 준다. 사실 값이 없는 틀은 규칙 3에 따라 빠진다(출처 접수번호가 없으면 출처 문장만 빠진다).
   - **출처만 남는 경우(RPL-327)**: 머리문장과 출처 문장을 제외한 분석 문장(금액·이익률·증감·전환)이 하나도 없으면 해석 전체를 생략한다(`OMITTED_NUMERIC_MISMATCH`). 분석 문장이 하나 이상 있으면 출처 문장을 항상 붙인다(접수번호가 있을 때).
   - 빈 목록, 중복 ID, 알 수 없는 ID는 지금처럼 `OMITTED_POLICY_VIOLATION`이다(규칙 2).
   - 머리문장(규칙 5)의 기간 표기가 없으면 증감 틀이 있어도 해석 전체를 생략한다.
9. 연간 값(`ANNUAL_12M`)의 전년 비교는 `전년 대비`로 쓴다. 분기 값은 `전년 동기 대비`로 쓴다.
   - 직전 분기(QoQ) 틀(`REVENUE_QOQ`·`OPERATING_PROFIT_QOQ`·`OPERATING_PROFIT_QOQ_TURN`)은 연간 값에서 항상 null이다(방어 규칙, RPL-327 N1). 연간 원자료에는 직전 분기 비교가 없다.
10. 금액·비율의 표기는 `formatKrw`·`formatPct`로 고정한다(쉼표, 원, 소수 2자리, %).
11. 틀 목록(ID · 사실 필드 · 문장 형태, 정의 순서):

| 순서 | 틀 ID | 사실 필드 | 문장 형태 |
| --- | --- | --- | --- |
| 1 | `REVENUE_AMOUNT` | 매출액 | `매출액은 {금액}입니다.` |
| 2 | `OPERATING_PROFIT_AMOUNT` | 영업이익 | `영업이익은 {금액}입니다.` |
| 3 | `OPERATING_MARGIN` | 영업이익률 | `영업이익률은 {부호 포함 비율}입니다.` |
| 4 | `REVENUE_QOQ` | 직전 분기 대비 매출액 증감률 | `직전 분기 대비 매출액은 {절댓값} {증가|감소}했습니다.` 또는 `…증감률은 0.00%입니다.` |
| 5 | `OPERATING_PROFIT_QOQ` | 직전 분기 대비 영업이익 증감률 | 위와 같은 형식 |
| 6 | `OPERATING_PROFIT_QOQ_TURN` | 직전 분기 기준 영업이익 부호 전환 | `직전 분기 대비 영업이익은 적자로 전환했습니다.` · `흑자로 전환했습니다.` · `적자가 이어졌습니다.` (규칙 7, 해당할 때만) |
| 7 | `REVENUE_YOY` | 전년 동기 대비 매출액 증감률 | `전년 동기 대비 매출액은 {절댓값} {증가|감소}했습니다.` 또는 0 형식. 연간 값은 `전년 대비` |
| 8 | `OPERATING_PROFIT_YOY` | 전년 동기 대비 영업이익 증감률 | 위와 같은 형식 |
| 9 | `OPERATING_PROFIT_YOY_TURN` | 전년 동기 기준 영업이익 부호 전환 | `전년 동기 대비 영업이익은 적자로 전환했습니다.` · `흑자로 전환했습니다.` · `적자가 이어졌습니다.` (규칙 7, 해당할 때만) |
| 10 | `SOURCE_RECEIPT` | 접수번호 | `출처는 DART 정기보고서(접수번호 {접수번호})입니다.` |

   - 증감·전환 틀(4~9번)과 출처 틀(10번)은 모델 선택과 상관없이 사실 값이 있으면 항상 나간다(규칙 8). 금액·이익률 틀(1~3번)만 모델 선택에 따른다.
   - 기간 머리문장은 위 목록에 없다. 규칙 5에 따라 코드가 항상 맨 앞에 붙인다.
   - 연간 값은 규칙 11의 표에서 `전년 동기 대비`가 `전년 대비`로 바뀐다(규칙 9).

12. 틀 문장은 투자 권유·전망 어휘(`FinanceAdvicePhrases`)를 포함하지 않는다. 단위 테스트로 고정한다.
13. 반례 처리: 자유 문장을 전제로 한 오류(숫자 바꿔치기, 방향어 오류, 항목 오류, 권유 문장, 기간 누락)는 이 구조에서 발생하지 않는다. 모델이 낸 문장 문자열은 틀 ID로 인식되지 않으면 `OMITTED_POLICY_VIOLATION`으로 버린다.
14. 한계: 틀 문장의 의미는 코드 테스트가 고정한다. 새 틀 추가·문장 형태 변경은 계약 변경이므로 이 문서를 먼저 고친다. 2단계 실제 모델은 `EarningsInterpretationPort`의 구현만 교체하며, ID 목록 출력 규칙을 따라야 한다.

## 면책

모든 응답에 `disclaimer` 필드가 있다. 키 미설정 응답도 포함한다. FE는 이 문구를 생략하지 않는다.

## 1단계에서 아직 안 되는 것

- 실제 DART 호출 검증: 키가 없어 NOT_RUN. 테스트는 합성 fixture gateway로만 수행했다.
- 응답 `metrics`의 증감률 값: 기준값이 음수여도 계산값을 그대로 낸다(예: 기준 -100 → 이번 -50이면 `+50.00`). 문장에서는 규칙 7로 증감률 대신 적자 상태 문장을 쓰지만, FE가 `metrics`를 직접 표시하면 방향을 오해할 수 있다. 이 값을 null로 바꾸는 것은 외부 응답 값 변경이므로 별도 결정이 필요하다.
- 실제 AI 호출: 가짜 모델만 연결했다. 키·비용 한도 준비 후 2단계에서 `EarningsInterpretationPort` 구현만 교체한다.
- 종목코드→고유번호 매핑: 적재 로직이 아직 없어 실제 실행 시 `UNKNOWN_COMPANY`가 나온다(RPL-298 후속).
- 운영 프로필: 등록하지 않는다. 운영 노출은 별도 Owner 결정이다.
- 신뢰 컨텍스트(trusted-context) 경로 허용: `dev` 프로필에서만 `POST /finance/dart-earnings/analysis` 하나를 허용한다(정확한 경로·메서드 일치, 접두사·와일드카드 없음). 운영 프로필 노출과 키 주입은 별도 Owner 결정이다. 이 경로는 보안 경계 변경이므로 Draft PR 병합 전 Owner 확인을 받는다.
- 키 주입: `dev`에서 `FINANCE_DART_API_KEY`는 환경변수로만 받는다. 기본값은 빈 값이며, 비어 있으면 기동은 성공하고 `DATA_SOURCE_NOT_CONFIGURED`로 응답한다.
