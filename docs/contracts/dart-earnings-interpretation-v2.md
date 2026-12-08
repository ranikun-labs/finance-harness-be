# DART 기업 실적 조회·해석 API v2 (RPL-300, RPL-353)

이 문서는 v1(`docs/contracts/dart-earnings-interpretation-v1.md`)을 대체한다.
목적은 BE·Shared AI·FE의 후속 PR이 같은 기준으로 움직이게 하는 것이다.
이 문서는 계약만 정한다. 코드는 바꾸지 않았다.

## 0. 읽는 법

- v1 규칙은 아래에서 바꾼다고 적은 곳을 빼고 그대로 유효하다. 요청·응답 필드, 틀 목록(v1 "해석 문장 생성 규칙" 11번), 호출 제한, 면책은 v1을 따른다.
- 각 항목에 현재 코드 상태를 구분해 적는다. **현재**는 이미 있는 동작, **v2 요구**는 후속 PR이 만들어야 하는 동작이다.
- 근거 표기는 `파일:행`이다. 행 번호는 이 문서 작성 시점(base `origin/main`)이다.
- 아래 Owner 결정(2026-12-08)이 정본이다. 이 문서는 새 결정을 추가하지 않는다.
- 필드·상태 이름 중 "제안"으로 표시한 것은 구현 PR에서 이 문서를 먼저 고쳐 확정한다.

## 1. 실제 상태 (2026-12-08)

- DART 실호출: **NOT_RUN**. 키가 없어 합성 fixture로만 검증했다.
- OpenAI 실호출: **NOT_RUN**. 해석 포트는 가짜 모델이다(`DartEarningsConfiguration.kt:32-33`).
- 종목코드→고유번호(corp_code) 매핑: 적재 로직이 없다. 기본값이 빈 맵이라 실제 실행 시 `UNKNOWN_COMPANY`가 나온다.
  - `DartEarningsTool.kt:49`의 `DartCompanyCodeMap(emptyMap())`.
  - `DartEarningsConfiguration.kt:29-30`이 매핑을 넘기지 않고 `DartEarningsTool(gateway = ...)`만 만든다.
- 질문 문장 → 요청 변환, Finance → Shared AI 호출, 일일 AI 상한, 전체 응답 예산은 아직 없다.

## 2. 역할 분리 (결정 A)

- 계산은 코드가 한다. v1과 같다(`DartEarningsTool.kt:44-46`).
- 모델은 **문장 틀 ID만 고른다.** 숫자·방향어·단위·기간은 코드가 사실 값으로 채운다.
  - 현재: `EarningsSentenceComposer.compose(selected, facts)`가 틀 ID로만 문장을 만든다(`DartEarningsQueryService.kt:98-104`).
  - 모델의 자유 문장은 응답에 들어갈 경로가 없다. 틀 ID가 아니면 `OMITTED_POLICY_VIOLATION`이다(v1 규칙 2·13).
- **사실·해석·모름 3구분(v2 요구).** 응답에 구분을 추가한다. 구분과 문구는 모두 코드가 소유한 틀이다. 모델은 해석 구분에 쓸 틀 ID만 고른다.

### 2.1 응답 필드 제안

기존 `interpretation.status`·`interpretation.text`는 유지한다. `text`는 아래 `sections`를 순서대로 이은 문자열이며 기존 FE가 그대로 읽을 수 있다.

```json
"interpretation": {
  "status": "GENERATED",
  "text": "...",
  "sections": [
    {"kind": "FACT", "templateId": "REVENUE_AMOUNT", "text": "매출액은 1,100,000원입니다."},
    {"kind": "INTERPRETATION", "templateId": "<해석 틀 ID>", "text": "..."},
    {"kind": "UNKNOWN", "templateId": "<모름 틀 ID>", "text": "전년 동기 비교는 조회하지 않아 알 수 없습니다."}
  ]
}
```

| `kind` | 뜻 | 누가 만드나 |
| --- | --- | --- |
| `FACT` | DART 공시 수치와 코드 계산 값을 그대로 말한다. v1 틀 1~10번과 머리문장이 여기에 속한다 | 코드 틀 + 사실 값 |
| `INTERPRETATION` | 사실 값의 대소·방향만으로 코드가 판정한 고정 문장이다. 전망·권유 어휘는 쓰지 않는다(v1 규칙 12) | 모델이 틀 ID만 고르고, 문장은 코드가 채운다 |
| `UNKNOWN` | 이 응답이 알려 줄 수 없는 것(미조회·결측·해석 불가)을 말한다 | 코드가 상태에서 결정한다. 모델은 관여하지 않는다 |

- `UNKNOWN`은 모델 선택과 상관없이 해당 상태가 있으면 항상 넣는다(v1 규칙 8과 같은 방식).
- `INTERPRETATION` 틀의 목록·문장은 이 문서에 아직 정하지 않는다. Shared AI·BE 구현 PR에서 이 문서를 먼저 고쳐 확정한다.
- 해석이 `UNAVAILABLE`이거나 생략돼도 `FACT`와 `UNKNOWN`은 코드가 만들 수 있으므로 수치 응답은 그대로 나간다(v1 "역할 분리" 마지막 줄).

## 3. 질문 → 요청 변환 (결정 B)

사용자가 한국어 질문(예: 종목명과 기간이 든 문장)을 입력하면 서버가 요청(`stockCode`·`bsnsYear`·`period`·`basis`)으로 바꾼다.

- 변환은 **결정적 파서**다. 모델에 맡기지 않는다. 같은 질문은 항상 같은 요청이 된다.
- 종목명 → 종목코드는 **사전**으로 찾는다. 사전에 없는 이름은 추측하지 않는다.
- 해석에 실패하면 **"모름" 상태**로 응답한다. DART·AI를 호출하지 않는다.
  - 상태 이름 제안: 최상위 `status = UNRESOLVED_QUESTION`.
  - 응답에 직접 입력 폼 안내를 싣는다: FE 경로 `/app/analysis`(제안 필드: `guide.route`).
  - 사용자별 DART 호출 제한(30회/일)을 쓰지 않는다. DART를 호출하지 않았기 때문이다.
- 파서가 요청을 만들면 이후 흐름은 기존 엔드포인트와 같다(v1 "요청"의 검증 규칙을 따른다).
- 질문을 받는 엔드포인트 형태(새 경로 또는 기존 경로 확장)는 구현 PR에서 이 문서를 먼저 고쳐 확정한다.

### 3.1 corp_code 매핑 적재가 선행 조건이다

- 사전이 종목코드를 찾아도 corp_code 매핑이 없으면 `UNKNOWN_COMPANY`다. 현재 기본값은 빈 맵이다(`DartEarningsTool.kt:49`, `DartEarningsConfiguration.kt:29-30`).
- 실제 사용 전에 DART `corpCode.xml`에서 종목코드(6자리) ↔ corp_code(8자리) 매핑을 적재하는 로직과 `DartCompanyCodeMap` 주입이 필요하다(`DartEarningsTool.kt:23-41`, RPL-298 후속).
- 이 적재가 없으면 질문 파서가 맞아도 모든 요청이 `UNKNOWN_COMPANY`로 끝난다. 적재는 파서 PR보다 먼저 또는 함께 끝나야 한다.
- 매핑 형식 검증은 현재 코드를 유지한다(종목코드 6자리, 고유번호 8자리 숫자. `DartEarningsTool.kt:25-29`).

## 4. Finance → Shared AI 호출 (결정 C)

- Finance가 Shared AI를 호출할 때는 **별도 서비스 호출**로 한다. Finance 프로세스 안에서 모델을 직접 부르지 않는다.
- **서비스 인증이 필수**다. 인증 없는 호출은 Shared AI가 거부한다.
- 범위는 **dev 한정 최소 경로**다. 운영 프로필에는 열지 않는다(v1 "운영 프로필: 등록하지 않는다"와 같다).
- 호출 내용은 사실 값(`EarningsFacts`)과 허용 틀 ID 목록이며, 응답은 틀 ID 목록뿐이다(`DartEarningsQueryService.kt:73-99`).
- **이 연결의 구현은 별도 고위험 PR이다.** 서비스 간 인증·경계 변경이므로 Owner 승인 후에만 진행한다. 이 문서 PR은 구현 승인이 아니다.
- 현재 상태: 연결 없음. 가짜 모델(`DeterministicEarningsInterpretationAdapter`)만 쓴다(`DartEarningsConfiguration.kt:32-33`).

## 5. 모델·비용 상한 (결정 D)

- 해석 모델은 **저비용 모델 1개**만 쓴다. 모델 이름은 이 문서에 적지 않는다(구현 설정으로 둔다).
- 전체 AI 호출은 **하루 100회** 상한이다. 서버 전체 합계이며 한국 표준시(Asia/Seoul) 날짜 기준이다.
  - 사용자별 DART 호출 일 30회(v1 "호출 제한과 캐시")와 **별개**다. 둘 다 적용한다.
- 100회를 넘으면 **해석만 생략**하고 수치는 그대로 반환한다.
  - 해석 상태 제안: `interpretation.status = OMITTED_QUOTA`, `text = null`.
  - 최상위 `status`와 수치는 바뀌지 않는다. DART 호출·사용자별 한도는 영향받지 않는다.
- AI 호출 횟수는 모델에 실제로 요청한 횟수만 센다. 캐시 적중과 `SKIPPED`는 세지 않는다.
- v1과 같은 한계: 인스턴스 메모리 카운터는 재시작·다중 인스턴스에서 어긋난다. 공유 저장소 이전은 Owner 결정이다(v1 "한계").

## 6. 응답 시간 예산 (결정 E)

전체 응답 예산은 **20초**다.

| 구간 | 예산 |
| --- | --- |
| DART 조회 합계 | 12초 (이 안에 연결 5초 포함) |
| AI 해석 | 5초 |
| 여유 | 3초 |

- 현재 코드는 이 예산을 지키지 못한다. DART 연결 5초, 요청 15초, 한 조회당 최대 3회 호출이 각각 따로 걸려 있다(`DartOpenApiGateway.kt:114,121`, v1 "같은 키 동시 요청").
- v2 요구: DART 3회 호출 전체에 12초 합계 마감 시간(deadline)을 둔다.
  - 마감을 넘으면 남은 호출을 하지 않고, 이미 받은 값으로 응답한다. 못 받은 비교는 8.1절 상태 코드로 알린다.
- v2 요구: AI 호출이 5초를 넘으면 중단한다.
- 전체 20초를 넘기면 **해석 `UNAVAILABLE`, 수치만 반환**한다. 이미 계산된 수치는 버리지 않는다.
- single-flight로 기다리는 요청도 같은 마감을 따른다. v1의 "별도 대기 상한 없음"은 v2에서 이 예산으로 바뀐다.
- FE 엣지 타임아웃은 **25초**다. 서버 예산(20초)보다 길어야 FE가 서버의 정상 응답(수치만 반환 포함)을 받을 수 있다.

## 7. 비밀 관리 (결정 F)

- 비밀은 AWS Secrets Manager의 dev 경로(`dev/finance/...`)에 둔다.
- DART 키는 **Finance 실행 역할**이 읽는다. OpenAI 키는 **Core 실행 역할**이 읽는다. Finance는 OpenAI 키를 읽지 않는다.
- 키 값·ARN·계정 ID는 이 문서와 코드·PR 본문에 쓰지 않는다.
- 현재 상태: DART 키는 환경변수 `FINANCE_DART_API_KEY`로만 받는다. 비어 있으면 `DATA_SOURCE_NOT_CONFIGURED`다(`DartEarningsConfiguration.kt:30`). Secrets Manager 연동은 아직 없다.
- 실제 경로 이름·권한 부여는 인프라 변경이므로 이 문서 범위 밖이다.

## 8. 상태 코드 변경

### 8.1 비교 조회 건너뜀 (RPL-308 N1)

문제: 직전 분기 조회가 `LIMIT_EXCEEDED`이면 전년 동기를 조회하지 않고 `priorYear = null`로 둔다. 최상위 `status`는 `OK`로 남는다(`DartEarningsTool.kt:89-96`). FE는 `priorYear = null`이 "해당 없음"인지 "조회 못 함"인지 구분할 수 없다.

v2 요구: 비교 조회 상태를 기계가 읽는 필드로 낸다. 필드 이름은 제안이다.

```json
"comparisons": {
  "previousQuarter": "COMPUTED",
  "priorYear": "SKIPPED_LIMIT_EXCEEDED"
}
```

| 값 | 뜻 |
| --- | --- |
| `COMPUTED` | 조회에 성공했고(`OK`·`PARTIAL`) 증감률을 계산했다 |
| `NOT_APPLICABLE` | 비교 대상이 없다. 직전 분기는 `Q1`·`ANNUAL`에서 해당한다(`DartEarningsTool.kt:85-87`) |
| `FAILED` | 조회했지만 사용할 수 없는 상태였다. 세부 원인은 해당 `previousQuarter`·`priorYear`의 `status`에 있다 |
| `SKIPPED_LIMIT_EXCEEDED` | 앞 조회가 DART 한도 초과여서 조회하지 않았다 |
| `SKIPPED_TIME_BUDGET` | 6절 조회 마감 때문에 조회하지 않았다 |

- 최상위 `status`는 지금처럼 `OK`를 유지한다(외부 응답 호환). 판단은 `comparisons`로 한다.
- 현재 기간(`current`)을 못 받으면 비교 조회를 하지 않으므로 `comparisons`는 `null`이다(확정. 검수 MINOR-2). 이때 `status`가 실패 사유를 나타낸다.
- 기존 `previousQuarter`·`priorYear` 필드와 값 규칙은 그대로 둔다(하위호환).
- `SKIPPED_*`·`FAILED`가 있으면 해당 비교의 `UNKNOWN` 문장을 넣는다(2.1절). 해석 문장에는 해당 증감률을 쓰지 않는다(현재도 값이 null이면 빠진다. v1 규칙 3).
- 캐시 대상이 아니다(v1 "캐시 대상": 비교 값이 하나라도 실패하면 캐시하지 않음). 이 규칙은 `SKIPPED_*`에도 적용한다.

### 8.2 N2·N3: 실호출 확인 후 방향만

- N2 currency: 통화가 `KRW`가 아니거나 비어 있을 때의 처리 방향은 DART 실호출로 실제 응답을 본 뒤 정한다. 현재는 `UNSUPPORTED_CURRENCY`로 거부한다(`DartEarningsTool.kt:140-150`).
- N3 기간 라벨: `reportedPeriodLabel`은 DART 원문 `thstrm_nm`이며 형식 검증(40자 이하 문자·숫자)을 통과한 값만 낸다(`DartEarningsTool.kt:177`, `:285`). 라벨 형태와 머리문장의 관계는 실호출 확인 후 정한다.
- 두 항목 모두 실호출이 NOT_RUN인 지금은 계약을 바꾸지 않는다.

## 9. 응답 정합 정정 (v1 79행, 이 PR 전 기준)

v1은 "결과가 없을 때 `current`, `previousQuarter`, `priorYear`, `metrics`, `currency`, `disclosureStatus`, `retrievedAtKst`는 `null`"이라고 적었다. 실제 코드 동작은 다르다. 아래가 맞다.

| 경우 | `current` | `previousQuarter`·`priorYear` | `metrics` | `currency`·`disclosureStatus`·`retrievedAtKst` |
| --- | --- | --- | --- | --- |
| `DATA_SOURCE_NOT_CONFIGURED` | `null` | `null` | `null` | `null` |
| 그 밖의 비정상 상태(`NO_DATA`·`UNKNOWN_COMPANY`·`KEY_ERROR` 등) | **객체**(`status`=원인 상태, 수치 `null`, `notes`에 "조회 상태: …") | `null` | **객체**(모든 값 `null`) | 값 있음(`KRW`, `CONFIRMED`, 조회 시각) |

- 근거: `DartEarningsController.kt:125-139`. `analysis`가 없을 때만 필드가 `null`이고, `DataSourceNotConfigured`일 때만 `analysis = null`이다(`DartEarningsQueryService.kt:46-52`).
- 비정상 상태에서도 `current`는 `emptyFigures`로 만든 객체다(`DartEarningsTool.kt:198-217`, `:260-270`). `rejected`·`assemble`은 항상 `currency="KRW"`, `disclosureStatus="CONFIRMED"`, `retrievedAtKst`를 채운다(`DartEarningsTool.kt:242-257`).
- `current`가 사용 불가 상태이면 직전 분기·전년 동기는 조회하지 않아 `null`이다(`DartEarningsTool.kt:77-79`).
- FE는 "결과 없음"을 `current == null`로 판단하지 않는다. 최상위 `status`와 `current.status`로 판단한다.
- `interpretation`은 항상 객체다. `OK`가 아니면 `SKIPPED`, `text = null`이다(`DartEarningsQueryService.kt:54-58`).
- v1의 `DATA_SOURCE_NOT_CONFIGURED` 예시(v1 81~95행)는 `currency`·`disclosureStatus`·`retrievedAtKst`·`metrics`를 `null`로 낸다. 이 정정과 일치한다.

## 10. 캐시 키에 모델 버전 추가 (v1 "2단계" 항목 → v2 요구)

- v1: 해석 포트가 결정적(가짜 모델)이라 해석이 키 입력이 아니었고, "2단계에서 모델이 바뀌면 키에 모델 버전을 추가해야 한다"고 적었다(v1 133행, 이 PR 전 기준).
- v2 요구: 실제 모델을 연결하는 PR에서 캐시 키를 `(stockCode, bsnsYear, period, basis, modelVersion)`으로 바꾼다.
  - `modelVersion`은 해석에 쓰는 모델과 틀 목록 버전을 구분하는 값이다. 모델이나 틀이 바뀌면 이전 해석이 재사용되지 않는다.
- 해석 상태가 `UNAVAILABLE`·`OMITTED_QUOTA`인 결과를 24시간 캐시에 넣어 해석 없는 응답이 굳는 것을 막아야 한다. 구현 PR에서 이 처리를 확정한다(열린 항목).
- 나머지 캐시·호출 제한 규칙은 v1과 같다.

## 11. 이 문서가 하지 않는 것

- 코드 변경. 이 PR은 계약 문서만 바꾼다.
- DART·OpenAI 실호출. 둘 다 **NOT_RUN**이다.
- Finance → Shared AI 연결 구현, 서비스 인증, Secrets Manager 연동. 각각 별도 PR이며 연결 PR은 고위험으로 Owner 승인이 필요하다.
- 운영 프로필 노출. v1과 같이 별도 Owner 결정이다.

## 12. 구현 순서 제안 (구속력 없음)

1. corp_code 매핑 적재(3.1절).
2. 비교 조회 상태 `comparisons`와 `sections` 필드(2.1·8.1절). BE.
3. 질문 파서와 종목명 사전(3절). BE.
4. 시간 예산·일일 AI 상한(5·6절). BE.
5. Shared AI 연결(4절). 고위험, Owner 승인 후.
6. FE: `comparisons`·`sections`·`UNRESOLVED_QUESTION` 표시, 엣지 타임아웃 25초.
