# DART 기업 실적 조회·해석 API v2 (RPL-300, RPL-353, RPL-362)

이 문서는 v1(`docs/contracts/dart-earnings-interpretation-v1.md`)을 대체한다.
목적은 BE·Shared AI·FE의 후속 PR이 같은 기준으로 움직이게 하는 것이다.
이 문서는 계약만 정한다. 코드는 바꾸지 않았다.

## 변경 이력

- RPL-380 (2026-12-08): 질문 파서 후속 보완. 회사명 뒤 단어의 끝 조사를 떼고 비회사 어휘와 비교하도록 정했고(예: "실적은"), 지난해·전년·전년도를 비회사 어휘로 정했다(연도 실패로 안내). 분기보고서를 비회사 어휘 목록에 넣었다. 2.1절 예시의 `sections` 순서를 3.0절·2.1절 규칙(출처 → 해석)에 맞췄다.
- RPL-362 (2026-12-08): 해석 문장은 코드가 모두 만든다(모델 호출은 보류, Owner 결정 "지금은 코드, AI는 나중"). 해석 틀(INTERPRETATION)·표시값 판정 규칙·상태 매핑·문장 연결 규칙을 확정했다. 1절을 `origin/main` c57842a 기준으로 갱신했다. 질문 파서·corp_code 적재·비교 상태는 이미 코드에 있으므로 3.1·8.1절의 "적재 필요"·"제안" 표현을 현재 상태로 고쳤다.

## 0. 읽는 법

- v1 규칙은 아래에서 바꾼다고 적은 곳을 빼고 그대로 유효하다. 요청·응답 필드, 호출 제한, 면책은 v1을 따른다.
- 각 항목에 현재 코드 상태를 구분해 적는다. **현재**는 이미 있는 동작, **v2 요구**는 후속 PR이 만들어야 하는 동작이다.
- 근거 표기는 `파일:행`이다. 1절·2절·3절·8.1절의 행 번호는 `origin/main` c57842a 기준으로 확인했다. 8.2·9·10절의 행 번호는 v1 시점 값이고 이번 작업에서 다시 확인하지 않았다.
- Owner 결정(2026-12-08, "지금은 코드, AI는 나중")이 정본이다. 이 문서는 그 결정을 계약으로 옮기며 새 결정을 추가하지 않는다.
- 확정 표시: 이름이 **확정**이면 이 문서가 기준이다. **제안**이면 구현 PR에서 이 문서를 먼저 고쳐 확정한다.
  - 확정(RPL-362): `comparisons`와 그 값 5개, `UNRESOLVED_QUESTION`, `guide.route`, `interpretation.sections`와 `kind`·`templateId`·`text`, 2.2·2.3절의 틀 ID.
  - 제안 유지: `OMITTED_QUOTA`, `modelVersion`, 3절 질문 엔드포인트 형태.

## 1. 실제 상태 (c57842a, 2026-12-08)

- DART 실호출: **NOT_RUN**. 키가 없어 합성 fixture로만 검증했다.
- 해석 모델 실호출(Shared AI·OpenAI): **NOT_RUN**. 모델은 호출하지 않는다(Owner 결정 2026-12-08). 현재 빈은 틀을 전부 코드로 고르는 결정적 구현이다(`DartEarningsConfiguration.kt:43`, `DeterministicEarningsInterpretationAdapter`).
- 종목코드→고유번호(corp_code) 적재: **코드는 있고 데이터가 없다**(RPL-361).
  - 적재 함수 `DartCorpCodeCatalog.loadFromClasspath()`(`DartCorpCodeCatalog.kt:82`)를 빈으로 만들고(`DartEarningsConfiguration.kt:31`), `companyCodeMap()`을 `DartEarningsTool`에 넘긴다(`DartEarningsConfiguration.kt:37-40`).
  - 그런데 리소스 `src/main/resources/finance/dart/corp-codes.tsv`는 헤더 한 줄뿐이라 항목이 0건이다. 그래서 실행하면 모든 요청이 `UNKNOWN_COMPANY`다.
  - 데이터 생성 스크립트 `scripts/dart/refresh-corp-codes.sh`는 있으나 실행은 **NOT_RUN**이다.
- 비교 상태 `comparisons`(RPL-358): **구현됨**.
  - 계산: `DartEarningsTool.kt:111-122`. 현재 기간을 못 받으면 `null`(`DartEarningsTool.kt:81`).
  - 응답: `DartEarningsController.kt:137-139`.
  - `SKIPPED_TIME_BUDGET`은 값만 정의돼 있고 어떤 경로에서도 만들어지지 않는다(`DartEarningsTypes.kt:109-114` 주석).
- 질문 파서(RPL-361): **구현됨, 엔드포인트 미연결**.
  - 파서 `DartQuestionParser`(`DartQuestionParser.kt:60`), 실패 상태 `UNRESOLVED_QUESTION`(`DartQuestionParser.kt:45`), 안내 경로 `/app/analysis`(`DartQuestionParser.kt:11`).
  - `DartEarningsQuestionService`(`DartQuestionParser.kt:224`)는 테스트에서만 쓰며, 컨트롤러와 설정에 연결되어 있지 않다. 그래서 질문 문장으로 조회하는 API는 아직 없다.
- 해석 상태: `EarningsInterpretationStatus` 5개(`EarningsInterpretation.kt:67-85`). 응답에는 `status`·`text`만 있고 `sections`는 없다(`DartEarningsController.kt:68-71`).
- 시간 예산: 없음. DART 연결 5초·요청 15초(`DartOpenApiGateway.kt:114,121`).
- 일일 AI 상한: 없음(카운터 코드 없음).
- 질문 문장 → 요청 변환 API, 해석 시간 예산, 일일 AI 상한은 **v2 요구**다.

## 2. 역할 분리 (결정 A, 결정 G)

- **결정 A(유효)**: 계산은 코드가 한다. 매출액·영업이익·증감률·영업이익률은 `DartEarningsTool`이 계산한다(`DartEarningsTool.kt:45-48`).
- **결정 G(Owner 2026-12-08, "지금은 코드, AI는 나중")**: 해석 문장의 **모든 종류**(FACT·INTERPRETATION·UNKNOWN)를 코드가 판정하고 만든다. 모델은 현재 호출하지 않는다.
  - 이전 v1·v2 초안의 "모델이 틀 ID만 고른다"는 AI를 다시 켤 때 적용할 규칙으로만 남는다.
  - AI 재연결 시 모델은 **틀 ID만** 고른다. 숫자·방향어·단위·기간은 여전히 코드가 채운다. 자유 문장 경로는 없다.
- 모델 선택 경로(`EarningsInterpretationPort.selectTemplates`, `EarningsInterpretation.kt:63-65`)는 코드에 남겨 두되 기본 설정에서 비활성이다. 켜는 조건은 5절에 있다.
- 3구분(사실·해석·모름)은 응답 `sections`에 `kind`로 나눠 싣는다(2.1절).

### 2.1 응답 필드 (확정)

```json
"interpretation": {
  "status": "GENERATED",
  "text": "2025년 3분기(3개월) 기준입니다. 매출액은 1,100,000원입니다. 영업이익은 110,000원입니다. 영업이익률은 10.00%입니다. 직전 분기 대비 매출액은 10.00% 증가했습니다. 직전 분기 대비 영업이익은 10.00% 증가했습니다. 출처는 DART 정기보고서(접수번호 20251114000001)입니다. 직전 분기 대비 매출액과 영업이익이 모두 증가했습니다.",
  "sections": [
    {"kind": "FACT", "templateId": "PERIOD_HEADING", "text": "2025년 3분기(3개월) 기준입니다."},
    {"kind": "FACT", "templateId": "REVENUE_AMOUNT", "text": "매출액은 1,100,000원입니다."},
    {"kind": "FACT", "templateId": "OPERATING_PROFIT_AMOUNT", "text": "영업이익은 110,000원입니다."},
    {"kind": "FACT", "templateId": "OPERATING_MARGIN", "text": "영업이익률은 10.00%입니다."},
    {"kind": "FACT", "templateId": "REVENUE_QOQ", "text": "직전 분기 대비 매출액은 10.00% 증가했습니다."},
    {"kind": "FACT", "templateId": "OPERATING_PROFIT_QOQ", "text": "직전 분기 대비 영업이익은 10.00% 증가했습니다."},
    {"kind": "FACT", "templateId": "SOURCE_RECEIPT", "text": "출처는 DART 정기보고서(접수번호 20251114000001)입니다."},
    {"kind": "INTERPRETATION", "templateId": "INTERP_BOTH_UP", "text": "직전 분기 대비 매출액과 영업이익이 모두 증가했습니다."}
  ]
}
```

위 예시는 합성 값이다(실제 기업 아님). 전년 동기 항목은 설명을 줄이려 뺐다.

| `kind` | 뜻 | 누가 만드나 |
| --- | --- | --- |
| `FACT` | DART 공시 수치와 코드 계산 값을 그대로 말한다. 머리문장, v1 틀 1·2·3·4·5·7·8·10번 | 코드 틀 + 사실 값 |
| `INTERPRETATION` | 사실 값의 부호·대소만으로 코드가 고른 고정 문장(2.2절) | 코드(판정 + 고정 문장) |
| `UNKNOWN` | 이 응답이 알려 줄 수 없는 것(비교 건너뜀·조회 실패)을 말한다(2.3절) | 코드(비교 상태에서 결정) |

- **sections 순서 (확정)**: `FACT`(머리문장 → 금액 → 이익률 → 직전 분기 증감률 → 전년 동기 증감률 → 출처) → `INTERPRETATION`(기준별 최대 1문장, 직전 분기 기준 → 전년 동기 기준) → `UNKNOWN`(직전 분기 → 전년 동기).
  - v1 틀 6·9번(흑자·적자 전환)은 v2에서 `INTERPRETATION`으로 옮긴다. 판정 문장이기 때문이다(2.2절 1·2번).
  - 출처는 `FACT`의 마지막 항목이다. v1 순서(출처가 맨 끝)를 유지하되 해석 문장보다 앞에 둔다.
- **text 연결 규칙 (확정)**: `sections`의 `text`를 순서대로 **공백 한 칸**으로 잇는다. 줄바꿈은 넣지 않는다. 각 문장은 `.`으로 끝나므로 그대로 이어진다. `sections`가 비면 `text`는 `null`이다. `text`는 `sections`에서만 만든다.
- **상태별 채움 (확정)**: `GENERATED`일 때만 `sections`(`FACT`·`INTERPRETATION`·`UNKNOWN`)와 `text`를 채운다. 그 밖의 상태(`SKIPPED`·`UNAVAILABLE`·`OMITTED_*`)는 `sections = []`, `text = null`이다. v1의 `text = null` 규칙을 그대로 유지한다.
  - 생략 상태에서 비교를 건너뛴 사실은 `comparisons` 필드로만 드러난다. 예: 현재 기간이 `PARTIAL`이어도 비교 조회는 돌 수 있어 `SKIPPED_LIMIT_EXCEEDED`가 생길 수 있다(`DartEarningsTool.kt:93-98,118`). 이때 `interpretation`은 `SKIPPED`, `text`는 `null`이다(`DartEarningsQueryService.kt:54-58`).
- `UNKNOWN`은 상태가 있으면 항상 넣는다(`GENERATED`일 때). 해석 생략 상태에서도 비교 건너뜀은 `comparisons`로 기계가 읽을 수 있다.
- 해석이 생략돼도 `current`·`metrics`·`comparisons`는 그대로 나간다(v1 "역할 분리" 마지막 줄).

### 2.2 INTERPRETATION 틀 (확정, RPL-362)

판정 단위는 **기준 하나당 최대 1문장**이다. 기준은 직전 분기(`{L}` = 직전 분기 대비)와 전년 동기(`{L}` = 전년 동기 대비, 연간이면 전년 대비)다. 비교가 `COMPUTED`가 아니면 그 기준은 판정하지 않는다.

판정 입력은 **표시값**만 쓴다. 표시값은 소수 둘째 자리 반올림 값이다(2.4절). 입력 값은 다음과 같다.
- 매출 방향: `EarningsFacts`의 매출 증감률이 `null`이 아닐 때만 정의된다(기준 매출 > 0). `DartEarningsQueryService.kt:88-93`.
- 영업이익 방향: 영업이익 증감률이 `null`이 아닐 때만 정의된다(기준 영업이익 > 0이고 이번 영업이익 ≥ 0). `DartEarningsQueryService.kt:88-93`.
- 전환 판정: 기준 영업이익과 이번 영업이익의 부호. 0은 흑자도 적자도 아니다.
- 기준 영업이익이 `null`이면 0으로 보지 않는다. 판정하지 않으며 전환·지속 문장을 만들지 않는다.

첫 번째로 맞는 조건 하나만 쓴다.

| 순번 | 조건 | 틀 ID | 고정 문장 |
| --- | --- | --- | --- |
| 1 | 기준 영업이익 > 0, 이번 영업이익 < 0 | `INTERP_TURN_TO_LOSS` | `{L} 영업이익은 흑자에서 적자로 전환했습니다.` |
| 2 | 기준 영업이익 < 0, 이번 영업이익 > 0 | `INTERP_TURN_TO_PROFIT` | `{L} 영업이익은 적자에서 흑자로 전환했습니다.` |
| 3 | 기준 영업이익 < 0, 이번 영업이익 < 0 | `INTERP_LOSS_CONTINUES` | `{L} 영업이익은 적자가 이어졌습니다.` |
| 4 | 매출 방향과 영업이익 방향이 모두 정의되고 둘 다 0이 아님 | 아래 4-1~4-4 | |
| 5 | 매출 방향과 영업이익 방향이 모두 정의되고 둘 다 표시값 0.00% | `INTERP_NO_CHANGE` | `{L} 매출액과 영업이익의 증감률은 모두 0.00%입니다.` |
| 6 | 그 밖(한쪽만 0, 한쪽만 정의되지 않음 등) | 없음 | 문장을 만들지 않는다. 수치 문장(`FACT`)이 값을 말한다 |

- 4-1 매출 증가·영업이익 증가: `INTERP_BOTH_UP` → `{L} 매출액과 영업이익이 모두 증가했습니다.`
- 4-2 매출 감소·영업이익 감소: `INTERP_BOTH_DOWN` → `{L} 매출액과 영업이익이 모두 감소했습니다.`
- 4-3 매출 증가·영업이익 감소: `INTERP_REVENUE_UP_PROFIT_DOWN` → `{L} 매출액은 증가했지만 영업이익은 감소했습니다.`
- 4-4 매출 감소·영업이익 증가: `INTERP_REVENUE_DOWN_PROFIT_UP` → `{L} 매출액은 감소했지만 영업이익은 증가했습니다.`

- 금지 어휘: "성장", "개선", "악화", "호조", "부진", "회복", "전망", "기대", 그리고 투자 권유 어휘. 이 틀은 `증가`·`감소`·`흑자`·`적자`·`전환`·`지속`·`이어졌습니다`·`0.00%`만 쓴다(v1 규칙 12). 문장마다 사실만 말하고, "사실상 변화 없음" 같은 평가 문장은 쓰지 않는다.
- "변화 미미"는 **임계값을 두지 않고** 표시값 0.00%(조건 5)로 정한다. 버리는 것: "1% 미만" 같은 임계값. 임계값은 사업 판단이므로 코드가 정하지 않는다. 필요하면 Owner가 별도 결정한다.
- 적자 폭의 증감은 말하지 않는다(조건 3, v1 규칙 7).
- 기준 영업이익이 0이면 전환 문장을 만들지 않는다(v1 규칙 7, RPL-327 F2).

### 2.3 UNKNOWN 틀 (확정, RPL-362)

비교 상태(`comparisons`, 8.1절)에서 코드가 정한다. 모델은 관여하지 않는다.

| 비교 상태 | 틀 ID | 문장 |
| --- | --- | --- |
| `SKIPPED_LIMIT_EXCEEDED` | `UNKNOWN_COMPARISON_LIMIT` | `{L} 비교는 DART 일일 조회 한도 때문에 조회하지 않아 알 수 없습니다.` |
| `SKIPPED_TIME_BUDGET` | `UNKNOWN_COMPARISON_TIME` | `{L} 비교는 응답 시간 제한 때문에 조회하지 않아 알 수 없습니다.` |
| `FAILED` | `UNKNOWN_COMPARISON_FAILED` | `{L} 비교는 공시 자료를 가져오지 못해 알 수 없습니다.` |
| `COMPUTED`·`NOT_APPLICABLE` | 없음 | 문장을 만들지 않는다 |

- `{L}`은 `직전 분기 대비` 또는 `전년 동기 대비`(연간이면 `전년 대비`)다.

### 2.4 증감률 표기와 0 (확정, RPL-362)

- 증감률은 `changePct`에서 소수 둘째 자리 HALF_UP으로 반올림한 뒤 **반올림된 값의 부호**로 방향을 정한다(`DartEarningsTool.kt:335-340`).
- 표시값 > 0이면 `증가했습니다`, 표시값 < 0이면 `감소했습니다`. 값은 절댓값으로 쓴다.
- 표시값이 0.00%이면 방향어 없이 `증감률은 0.00%입니다.`로 쓴다. **정확히 0인 변화와 반올림으로 0.00%가 된 변화는 같은 문구**다.
  - 추천: 같은 문구. 이유: 화면에 보이는 값이 같고, 방향어를 쓰면 0.00%와 모순되기 때문이다.
  - 버리는 것: 원값이 0인지 구분하는 문구. 사용자에게 보이지 않는 정보라 잃는 것이 없다.
- "0.0% 증가"처럼 소수 자리가 맞지 않는 문구는 쓰지 않는다.
- 영업이익률도 소수 둘째 자리(v1 규칙 10)다.
- 숨은 비용: 반올림 값으로 방향을 정하면 원값과 표시값의 방향이 다를 수 있다. 예: 원값 +0.004%는 표시값 0.00%라 방향을 말하지 않는다. 허용한다. `metrics` 값은 원값 기준으로 바꾸지 않는다(v1 1단계 한계 줄과 같음).

### 2.5 interpretation.status 매핑 (확정, RPL-362)

모델을 부르지 않으므로 AI 관련 상태의 뜻을 아래처럼 정한다. 열은 **지금(코드 전용 생성)에서 나는 때**와 **AI를 다시 켠 뒤 나는 때**다.

| `status` | 지금(코드 전용) | AI 연결 후 | `text` |
| --- | --- | --- | --- |
| `GENERATED` | 최상위 `status`가 `OK`이고 머리문장이 만들어지며 머리문장·출처를 뺀 분석 문장(`FACT`의 금액·이익률·증감, `INTERPRETATION`)이 하나 이상(v1 규칙 8, `EarningsInterpretation.kt:176`) | 같음 | `sections`를 이은 문자열 |
| `SKIPPED` | 최상위 `status`가 `OK`가 아님(`PARTIAL` 포함, 현재 코드 기준) 또는 `DATA_SOURCE_NOT_CONFIGURED` | 같음 | `null` (`UNKNOWN`도 없음) |
| `UNAVAILABLE` | 생성기가 예외를 던져 문장을 만들지 못함(현재 `EarningsInterpretation.kt:161`의 `null` 경로) | 모델 호출 실패·빈 응답·20초 예산 초과(6절) | `null` |
| `OMITTED_NUMERIC_MISMATCH` | 머리문장·출처를 뺀 분석 문장이 하나도 없거나, 기간 머리문장을 만들 수 없음(v1 규칙 5) | 같음 | `null` |
| `OMITTED_POLICY_VIOLATION` | **정상 경로에서는 발생하지 않는다**(모델 미호출, 방어용). 코드 틀 목록과 맞지 않는 값이 들어오면 이 상태로 버린다 | 모델이 허용 목록 밖 ID, 중복, 빈 목록을 낼 때 | `null` |
| `OMITTED_QUOTA` (제안) | **발생하지 않는다**(AI 미연결) | AI 일일 100회 상한 초과(5절) | `null` |

- `OMITTED_POLICY_VIOLATION`의 의미 변화: v1에서는 "모델 선택이 허용 목록 밖"이었다. v2에서는 모델이 없으므로 **코드 틀 검증 실패**(정상 경로에서는 없음)와 AI 재연결 후의 **모델 출력 검증 실패**로 나뉜다.
- `UNAVAILABLE`의 의미 변화: v1에서는 "모델 호출 실패"였다. v2 코드 전용 상태에서는 생성기 예외다. AI 재연결 후에는 모델 호출 실패와 예산 초과가 된다.

## 3. 질문 → 요청 변환 (결정 B)

사용자가 한국어 질문(예: 종목명과 기간이 든 문장)을 입력하면 서버가 요청(`stockCode`·`bsnsYear`·`period`·`basis`)으로 바꾼다.

- 변환은 **결정적 파서**다. 모델에 맡기지 않는다. 같은 질문은 항상 같은 요청이 된다.
- 종목명 → 종목코드는 **사전**으로 찾는다. 사전에 없는 이름은 추측하지 않는다.
- 해석에 실패하면 **"모름" 상태**로 응답한다. DART·AI를 호출하지 않는다.
  - 상태 이름 (확정): 최상위 `status = UNRESOLVED_QUESTION`(`DartQuestionParseResult.STATUS`).
  - 응답에 직접 입력 폼 안내를 싣는다: `guide.route = /app/analysis`(확정, `DartQuestionGuide`).
  - 사용자별 DART 호출 제한(30회/일)을 쓰지 않는다. DART를 호출하지 않았기 때문이다.
- 파서가 요청을 만들면 이후 흐름은 기존 엔드포인트와 같다(v1 "요청"의 검증 규칙을 따른다).
- **현재 상태**: 파서는 있으나 엔드포인트와 설정에 연결되지 않았다(1절).
- 질문을 받는 엔드포인트 형태(새 경로 또는 기존 경로 확장)는 **제안**이다. 구현 PR에서 이 문서를 먼저 고쳐 확정한다.

### 3.0 질문 해석 규칙 (확정, RPL-363, RPL-380)

이 절은 `DartQuestionParser`의 기준이다. 순서는 길이 → 회사 → 연도 → 기간 → 구분이며, 첫 실패 이유 하나만 돌려준다.

**실패 이유 코드 (확정, 전체 11개).** 코드는 기계 판독용이고, 사용자에게는 쉬운 말로 풀어 보여준다.

| 코드 | 뜻 |
| --- | --- |
| `QUESTION_TOO_LONG` | 질문이 200자를 넘는다 |
| `NO_COMPANY` | 사전에서 회사를 찾지 못했다. 사전에 없는 이름·6자리 코드, 붙여 쓴 이름, 회사명 뒤에 비회사 말이 붙은 경우 |
| `AMBIGUOUS_COMPANY` | 후보가 둘 이상이다(같은 정규화 이름의 종목, 종목코드 둘 이상) |
| `NO_YEAR` | 연도가 없다. "지난해"·"전년"처럼 인정하지 않는 상대 표현만 있는 경우도 여기에 든다 |
| `AMBIGUOUS_YEAR` | 서로 다른 연도가 둘 이상이다(예: 2024년과 작년) |
| `UNSUPPORTED_YEAR` | 2015년보다 작거나 기준 연도보다 크다 |
| `NO_PERIOD` | 기간이 없다 |
| `AMBIGUOUS_PERIOD` | 기간 후보가 둘 이상이다. 범위 표현도 여기에 든다 |
| `UNSUPPORTED_PERIOD` | 4분기 단독 |
| `HALF_YEAR_UNDEFINED` | 상반기·하반기·반기 |
| `AMBIGUOUS_BASIS` | 연결과 별도가 함께 있다 |

**회사명 뒤 토큰 (확정, RPL-363 결정).**
- 회사명 바로 뒤 토큰이 없거나 아래 비회사 어휘이면 그 이름을 쓴다.
- 비회사 어휘: 숫자로 시작하는 토큰(연도·분기), Q1~Q4·1Q~4Q, 연간·사업보고서·분기·분기보고서·반기·상반기·하반기·연결·별도·실적·매출·매출액·영업이익·당기순이익·순이익·영업손익·작년·재작년·올해·금년·지난해·전년·전년도·연도·년도, 한 글자 조사(의·은·는·이·가·을·를·과·와·에·도·로)와 에서.
- 어휘 비교는 토큰 끝의 조사 한 글자를 뗀 형태로도 한다(3글자 이상 토큰만, 회사명 표기 규칙과 같다). 예: "실적은"→실적, "영업이익은"→영업이익, "매출이"→매출은 비회사 어휘다.
- "지난해"·"전년"·"전년도"는 상대 연도로 인정하지 않는다. 회사명 뒤에 와도 `NO_COMPANY`가 아니라 연도 실패(`NO_YEAR`)로 안내한다. 회사는 찾았으므로 "회사를 못 찾음"이라고 말하면 사실과 다르다. 버리는 것: "지난해"를 2025년으로 해석하는 편의. 상대 연도 표현을 넓히는 것은 후속 과제다.
- 그 밖의 토큰이면 `NO_COMPANY`다. 예: "카카오 모빌리티 2024년 3분기"는 카카오로 확정하지 않는다.
- `AMBIGUOUS_COMPANY`가 아니라 `NO_COMPANY`로 둔다. 이유: 사전에 그 자회사가 없어 고를 후보가 없고, "후보 중 하나"라는 안내는 사실과 다르다. 버리는 것: 후보 선택 안내.
- 종목코드를 직접 쓴 질문에는 이 규칙을 적용하지 않는다. 예: "900001 가나다전자 바이오 2024년 1분기"는 900001로 해석한다.
  - 종목코드와 회사명이 서로 다른 회사를 가리키면 `AMBIGUOUS_COMPANY`다(기존 동작 유지).
- 한계: 회사명 앞에 붙은 말은 검사하지 않는다("미래 카카오" → 카카오). 후속 과제.

**회사명 표기 (확정).** NFKC 정규화, 소문자화, ㈜·(주)·주식회사 제거, 공백·기호 무시. 3글자 이상 토큰 끝의 조사 한 글자(의·은·는·이·가·을·를·과·와)는 떼고 다시 비교한다.

**연도 (확정).**
- 인정하는 형태: `2024`·`2024년`(4자리), `24년`(두 자리는 `년`이 있어야 한다). 두 자리에 `년`이 없으면 연도로 보지 않는다.
- 상대 표현: `올해`·`금년` = 기준 시각(Asia/Seoul)의 연도, `작년` = 기준 연도 - 1, `재작년` = 기준 연도 - 2.
- 같은 연도가 여러 번 나오면 하나로 본다. 서로 다른 연도가 둘 이상이면 `AMBIGUOUS_YEAR`.
- 허용 범위: 2015년 이상, 기준 연도 이하(경계 포함). 두 자리 `30년`은 2030, `99년`은 2099로 읽고, 기준 연도를 넘으면 `UNSUPPORTED_YEAR`다.
- 한계: 연말·연초의 "올해 연간"은 보고서가 아직 없을 수 있다. 파서는 막지 않고 DART 조회 결과에 맡긴다. 기준 연도는 서버 날짜이므로 해가 바뀌면 "올해" 해석이 바뀐다.

**기간 (확정).**
- 1분기·Q1·1Q → `Q1`, 2분기·Q2·2Q → `H1`(DART 반기보고서 값, 기존 매핑 유지), 3분기·Q3·3Q → `Q3`, 연간·사업보고서 → `ANNUAL`.
- 4분기 단독 → `UNSUPPORTED_PERIOD`.
- 상반기·하반기·반기 → `HALF_YEAR_UNDEFINED`. 2분기가 함께 있어도 같다. 누적 여부가 계약에 정해지지 않아 해석하지 않는다.
- 범위(1~4분기, 1분기~3분기, 2~3분기)는 양 끝을 모두 후보로 넣어 `AMBIGUOUS_PERIOD`다. 한쪽만 골라 조용히 바꾸지 않는다.
- 서로 다른 기간 후보가 둘 이상이면 `AMBIGUOUS_PERIOD`다(예: 3분기와 사업보고서).

**연결·별도 (확정).** "별도"가 있으면 `SEPARATE`, 없으면 `CONSOLIDATED`(기본값). 둘 다 있으면 `AMBIGUOUS_BASIS`.

**해석 성공 결과 (확정).** 종목코드와 함께 사전에서 찾은 회사명(`corpName`)을 담는다. 이름은 사용자에게 "이 회사로 조회한다"를 보여주는 근거다.

### 3.1 corp_code 매핑 (RPL-361 반영)

- 적재 코드와 `DartCompanyCodeMap` 주입은 **구현됨**(1절). 이 항목의 "적재 로직이 필요하다"는 v2 초안의 표현은 폐기한다.
- **남은 선행 조건**: 리소스 파일 `finance/dart/corp-codes.tsv`에 실제 상장사 항목을 넣는 것이다. 지금은 헤더만 있다. 파일 생성은 `scripts/dart/refresh-corp-codes.sh`로 하며, 실행은 **NOT_RUN**이다(DART 키 필요).
- 이 데이터가 없으면 질문 파서가 맞아도 모든 요청이 `UNKNOWN_COMPANY`로 끝난다. 데이터 적재는 파서 연결 PR보다 먼저 또는 함께 끝나야 한다.
- 매핑 형식 검증은 현재 코드를 유지한다(종목코드 6자리, 고유번호 8자리 숫자. `DartEarningsTool.kt:40-41`).

## 4. Finance → Shared AI 호출 (결정 C)

- **현재 상태: 비활성.** Owner 결정(2026-12-08)에 따라 모델을 호출하지 않는다. 가짜 결정적 구현만 쓴다(`DartEarningsConfiguration.kt:43`).
- Finance가 Shared AI를 호출할 때는 **별도 서비스 호출**로 한다. Finance 프로세스 안에서 모델을 직접 부르지 않는다.
- **서비스 인증이 필수**다. 인증 없는 호출은 Shared AI가 거부한다.
- 범위는 **dev 한정 최소 경로**다. 운영 프로필에는 열지 않는다(v1 "운영 프로필: 등록하지 않는다"와 같다).
- 호출 내용은 사실 값(`EarningsFacts`)과 허용 틀 ID 목록이며, 응답은 틀 ID 목록뿐이다(`DartEarningsQueryService.kt:98-104`).
  - 재연결 시 틀 ID 선택은 **금액·이익률 틀(`REVENUE_AMOUNT`·`OPERATING_PROFIT_AMOUNT`·`OPERATING_MARGIN`)에만 적용한다.** FACT 증감·출처와 INTERPRETATION은 코드가 항상 넣는다. 이 부분은 v1 규칙 8의 Owner 결정과 같다.
- **이 연결의 구현은 별도 고위험 PR이다.** 서비스 간 인증·경계 변경이므로 Owner 승인 후에만 진행한다. 이 문서 PR은 구현 승인이 아니다.

## 5. 모델·비용 상한 (결정 D)

- **현재 상태: 비활성**(Owner 결정 2026-12-08). 템플릿 선택기 포트는 남아 있으나 실제 모델은 연결하지 않았다. 일일 100회 카운터 코드는 없다.
- 해석 모델은 **저비용 모델 1개**만 쓴다. 모델 이름은 이 문서에 적지 않는다(구현 설정으로 둔다).
- 전체 AI 호출은 **하루 100회** 상한이다. 서버 전체 합계이며 한국 표준시(Asia/Seoul) 날짜 기준이다.
  - 사용자별 DART 호출 일 30회(v1 "호출 제한과 캐시")와 **별개**다. 둘 다 적용한다.
- 100회를 넘으면 **해석만 생략**하고 수치는 그대로 반환한다.
  - 해석 상태 (제안): `interpretation.status = OMITTED_QUOTA`, `text`는 2.5절 규칙.
  - 최상위 `status`와 수치는 바뀌지 않는다. DART 호출·사용자별 한도는 영향받지 않는다.
- AI 호출 횟수는 모델에 실제로 요청한 횟수만 센다. 캐시 적중과 `SKIPPED`는 세지 않는다.
- v1과 같은 한계: 인스턴스 메모리 카운터는 재시작·다중 인스턴스에서 어긋난다. 공유 저장소 이전은 Owner 결정이다(v1 "한계").
- **기본 비활성 유지 조건**: 틀 ID 선택기와 상한 카운터는 구현을 남겨도 된다. 다만 켜기 전에 이 문서를 먼저 고친다. 공시 본문 등 **비수치 맥락**이 해석 입력에 들어오는 시점이 그 조건이다. 숨은 비용: 비활성 코드는 계약과 어긋나기 쉬우므로 켤 때 테스트로 다시 고정해야 한다.

## 6. 응답 시간 예산 (결정 E)

전체 응답 예산은 **20초**다.

| 구간 | 예산 |
| --- | --- |
| DART 조회 합계 | 12초 (이 안에 연결 5초 포함) |
| AI 해석 | 5초 |
| 여유 | 3초 |

- 현재 코드는 이 예산을 지키지 못한다. DART 연결 5초, 요청 15초, 한 조회당 최대 3회 호출이 각각 따로 걸려 있다(`DartOpenApiGateway.kt:114,121`, v1 "같은 키 동시 요청"). 전체 마감 코드는 없다.
- v2 요구: DART 3회 호출 전체에 12초 합계 마감 시간(deadline)을 둔다.
  - 마감을 넘으면 남은 호출을 하지 않고, 이미 받은 값으로 응답한다. 못 받은 비교는 8.1절 상태 코드로 알린다(`SKIPPED_TIME_BUDGET`).
- v2 요구: AI 호출이 5초를 넘으면 중단한다. AI가 꺼진 지금은 적용하지 않는다.
- 전체 20초를 넘기면 **해석 `UNAVAILABLE`, 수치만 반환**한다. 이미 계산된 수치는 버리지 않는다.
- single-flight로 기다리는 요청도 같은 마감을 따른다. v1의 "별도 대기 상한 없음"은 v2에서 이 예산으로 바뀐다.
- FE 엣지 타임아웃은 **25초**다. 서버 예산(20초)보다 길어야 FE가 서버의 정상 응답(수치만 반환 포함)을 받을 수 있다.

## 7. 비밀 관리 (결정 F)

- 비밀은 AWS Secrets Manager의 dev 경로(`dev/finance/...`)에 둔다.
- DART 키는 **Finance 실행 역할**이 읽는다. OpenAI 키는 **Core 실행 역할**이 읽는다. Finance는 OpenAI 키를 읽지 않는다.
- 키 값·ARN·계정 ID는 이 문서와 코드·PR 본문에 쓰지 않는다.
- 현재 상태: DART 키는 환경변수 `FINANCE_DART_API_KEY`로만 받는다(`application-dev.yml:15`, `application-local.yml:17`). 비어 있으면 `DATA_SOURCE_NOT_CONFIGURED`다(`DartEarningsConfiguration.kt:52`). Secrets Manager 연동은 아직 없다.
- 실제 경로 이름·권한 부여는 인프라 변경이므로 이 문서 범위 밖이다.

## 8. 상태 코드 변경

### 8.1 비교 조회 건너뜀 (RPL-308 N1, 구현됨: RPL-358)

문제(해결됨): 직전 분기 조회가 `LIMIT_EXCEEDED`이면 전년 동기를 조회하지 않고 `priorYear = null`로 둔다. 최상위 `status`는 `OK`로 남았다. FE는 `priorYear = null`이 "해당 없음"인지 "조회 못 함"인지 구분할 수 없었다.

현재: `comparisons` 필드로 구분한다(확정. 이름과 값은 아래와 같고 코드와 일치한다).

```json
"comparisons": {
  "previousQuarter": "COMPUTED",
  "priorYear": "SKIPPED_LIMIT_EXCEEDED"
}
```

| 값 | 뜻 |
| --- | --- |
| `COMPUTED` | 조회에 성공했고(`OK`·`PARTIAL`) 증감률을 계산했다 |
| `NOT_APPLICABLE` | 비교 대상이 없다. 직전 분기는 `Q1`·`ANNUAL`에서 해당한다(`DartEarningsTool.kt:113`) |
| `FAILED` | 조회했지만 사용할 수 없는 상태였다. 세부 원인은 해당 `previousQuarter`·`priorYear`의 `status`에 있다(`DartEarningsTool.kt:115,120`) |
| `SKIPPED_LIMIT_EXCEEDED` | 앞 조회가 DART 한도 초과여서 조회하지 않았다(`DartEarningsTool.kt:118`) |
| `SKIPPED_TIME_BUDGET` | 6절 조회 마감 때문에 조회하지 않았다(정의만 있음. 아직 생성되지 않는다) |

- 최상위 `status`는 지금처럼 `OK`를 유지한다(외부 응답 호환). 판단은 `comparisons`로 한다.
- 현재 기간(`current`)을 못 받으면 비교 조회를 하지 않으므로 `comparisons`는 `null`이다(확정. 검수 MINOR-2). 이때 `status`가 실패 사유를 나타낸다.
- 기존 `previousQuarter`·`priorYear` 필드와 값 규칙은 그대로 둔다(하위호환).
- `SKIPPED_*`·`FAILED`가 있으면 해당 비교의 `UNKNOWN` 문장을 넣는다(2.3절). `GENERATED`일 때만 넣는다(2.1절). 해석 문장에는 해당 증감률을 쓰지 않는다(값이 null이면 빠진다. v1 규칙 3).
- 캐시 대상이 아니다(v1 "캐시 대상": 비교 값이 하나라도 실패하면 캐시하지 않음). 이 규칙은 `SKIPPED_*`에도 적용한다(`DartEarningsCallLimits.kt:194-197`).

### 8.2 N2·N3: 실호출 확인 후 방향만

- N2 currency: 통화가 `KRW`가 아니거나 비어 있을 때의 처리 방향은 DART 실호출로 실제 응답을 본 뒤 정한다. 현재는 `UNSUPPORTED_CURRENCY`로 거부한다(v1 행 번호 기준 `DartEarningsTool.kt:140-150`).
- N3 기간 라벨: `reportedPeriodLabel`은 DART 원문 `thstrm_nm`이며 형식 검증(40자 이하 문자·숫자)을 통과한 값만 낸다. 라벨 형태와 머리문장의 관계는 실호출 확인 후 정한다.
- 두 항목 모두 실호출이 NOT_RUN인 지금은 계약을 바꾸지 않는다.

## 9. 응답 정합 정정 (v1 79행, 이 PR 전 기준)

v1은 "결과가 없을 때 `current`, `previousQuarter`, `priorYear`, `metrics`, `currency`, `disclosureStatus`, `retrievedAtKst`는 `null`"이라고 적었다. 실제 코드 동작은 다르다. 아래가 맞다.

| 경우 | `current` | `previousQuarter`·`priorYear` | `metrics` | `currency`·`disclosureStatus`·`retrievedAtKst` |
| --- | --- | --- | --- | --- |
| `DATA_SOURCE_NOT_CONFIGURED` | `null` | `null` | `null` | `null` |
| 그 밖의 비정상 상태(`NO_DATA`·`UNKNOWN_COMPANY`·`KEY_ERROR` 등) | **객체**(`status`=원인 상태, 수치 `null`, `notes`에 "조회 상태: …") | `null` | **객체**(모든 값 `null`) | 값 있음(`KRW`, `CONFIRMED`, 조회 시각) |

- 근거: `DartEarningsController.kt:127-150`(v1 시점 `:125-139`). `analysis`가 없을 때만 필드가 `null`이고, `DataSourceNotConfigured`일 때만 `analysis = null`이다(`DartEarningsQueryService.kt:46-52`).
- 비정상 상태에서도 `current`는 `emptyFigures`로 만든 객체다. `rejected`·`assemble`은 항상 `currency="KRW"`, `disclosureStatus="CONFIRMED"`, `retrievedAtKst`를 채운다.
- `current`가 사용 불가 상태이면 직전 분기·전년 동기는 조회하지 않아 `null`이다(`DartEarningsTool.kt:79-81`).
- FE는 "결과 없음"을 `current == null`로 판단하지 않는다. 최상위 `status`와 `current.status`로 판단한다.
- `interpretation`은 항상 객체다. `OK`가 아니면 `SKIPPED`, `text = null`이다(`DartEarningsQueryService.kt:54-58`). `GENERATED`가 아니면 `sections = []`, `text = null`이다(2.1절). 비교 건너뜀은 `comparisons`로만 드러난다.
- v1의 `DATA_SOURCE_NOT_CONFIGURED` 예시(v1 81~95행)는 `currency`·`disclosureStatus`·`retrievedAtKst`·`metrics`를 `null`로 낸다. 이 정정과 일치한다.

## 10. 캐시 키에 모델 버전 추가 (v1 "2단계" 항목 → v2 요구)

- v1: 해석 포트가 결정적(가짜 모델)이라 해석이 키 입력이 아니었고, "2단계에서 모델이 바뀌면 키에 모델 버전을 추가해야 한다"고 적었다(v1 133행).
- v2 요구: 실제 모델을 연결하는 PR에서 캐시 키를 `(stockCode, bsnsYear, period, basis, modelVersion)`으로 바꾼다.
  - `modelVersion`은 해석에 쓰는 모델과 틀 목록 버전을 구분하는 값이다. 모델이나 틀이 바뀌면 이전 해석이 재사용되지 않는다. (제안)
  - 틀 문장(2.2·2.3절)을 고치면 틀 버전도 올라가야 한다. 코드 전용 상태에서도 문장이 바뀌면 캐시된 응답이 옛 문장을 계속 낸다. 이 때문에 틀 버전 값은 지금부터 필요하다. 구현 PR에서 키 구조를 확정한다.
- 해석 상태가 `UNAVAILABLE`·`OMITTED_QUOTA`인 결과를 24시간 캐시에 넣어 해석 없는 응답이 굳는 것을 막아야 한다. 구현 PR에서 이 처리를 확정한다(열린 항목).
- 나머지 캐시·호출 제한 규칙은 v1과 같다.

## 11. 이 문서가 하지 않는 것

- 코드 변경. 이 PR은 계약 문서만 바꾼다.
- DART·AI 실호출. 둘 다 **NOT_RUN**이다.
- Finance → Shared AI 연결 구현, 서비스 인증, Secrets Manager 연동. 각각 별도 PR이며 연결 PR은 고위험으로 Owner 승인이 필요하다.
- 질문 파서 엔드포인트 연결과 corp_code 데이터 파일 생성. 각각 구현 PR이다.
- 운영 프로필 노출. v1과 같이 별도 Owner 결정이다.
- Owner 결정의 결정 기록 한 줄. 이 결정(2026-12-08)은 연결된 docs 레포의 결정 기록에 따로 남긴다. 이 문서는 그 자리를 대신하지 않는다.

## 12. 구현 순서 제안 (구속력 없음)

1. corp_code 데이터 파일 생성과 검증(3.1절). `scripts/dart/refresh-corp-codes.sh` 실행은 DART 키가 있을 때.
2. 코드 전용 해석 문장 생성: `sections`·`INTERPRETATION`·`UNKNOWN`·상태 매핑(2.1~2.5절, 8.1절). 기존 `DartEarningsQueryService.interpret`의 틀 선택을 코드 판정으로 바꾼다. BE.
3. 질문 파서 엔드포인트 연결(3절). 연결 형태 확정 후.
4. 시간 예산·일일 AI 상한 설계(5·6절). 상한은 AI를 켤 때만 구현.
5. Shared AI 연결(4절). 고위험, Owner 승인 후.
6. FE: `comparisons`·`sections`·`kind`·`UNRESOLVED_QUESTION` 표시, 엣지 타임아웃 25초.
