# 저널 DynamoDB 테이블과 권한 요구 (RPL-607)

운영 담당이 Terraform으로 테이블과 IAM 권한을 만들 때 필요한 내용만 적는다. 이 문서는 요구이며, 테이블은 아직 만들지 않았다.
구현과 동작 설명은 [`dynamodb-readstore-design.md`](dynamodb-readstore-design.md)에 있다.

- **확정**: 지금 코드가 그 값이 아니면 동작하지 않는다.
- **앱에 필요 없음**: 있어도 앱은 동작하지만 쓰지 않는다. 비용과 관리만 늘어나므로 만들지 않는다.
- **제안**: 코드가 강제하지 않는다. 만들기 전에 Owner가 정한다.
- 테이블을 만들어도 앱은 쓰지 않는다. `local`·`test` 밖의 프로필에서는 DynamoDB 모드로 기동하지 않는다.

## 테이블
| 항목 | 값 | 구분 |
|---|---|---|
| 테이블 수 | 1개. 저널, 목록, 회고, 멱등 기록이 함께 들어간다. 한 트랜잭션으로 쓰기 때문이다 | 확정 |
| 파티션 키 | `pk`, 문자열(S) | 확정 |
| 정렬 키 | `sk`, 문자열(S) | 확정 |
| GSI·LSI | 없음 | 앱에 필요 없음 |
| TTL | 쓰지 않음. 만료 시각 속성을 저장하지 않으며, 멱등 기록도 지우지 않는다 | 앱에 필요 없음 |
| Streams | 쓰지 않음 | 앱에 필요 없음 |
| 이름 | 코드에 고정된 이름이 없다. 정한 이름을 설정값으로 넣는다 | 제안 필요 |
| 용량 방식 | 온디맨드. 실제 사용량을 모르므로 측정 전에 용량을 고정하지 않는다 | 제안 |
| 온디맨드 최대 처리량 | 비용 상한으로 둔다. 값은 측정 뒤 정한다. 낮으면 스로틀이 나고 요청이 500으로 끝난다 | 제안 |
| 시점 복구(PITR) | 켬. PostgreSQL을 대신하는 유일한 원본이 된다 | 제안 |
| 삭제 방지 | 켬 | 제안 |
| 저장 암호화 | DynamoDB 기본 암호화(AWS 소유 키). 아래 "만들기 전 결정" 2번을 먼저 본다 | 제안 |

Terraform의 `attribute`에는 `pk`와 `sk`만 선언한다. 나머지 속성은 키가 아니므로 선언하지 않는다.

### 저장되는 항목
모든 항목의 `pk`는 `USER#<사용자 ID>`다. 사용자 ID, 연산 이름, 멱등 키의 `%`와 `#`은 `%25`와 `%23`으로 바꿔 넣는다.
`<시각>`은 숫자 20자리 문자열이다.

| 항목 | `sk` | 속성(형식) |
|---|---|---|
| 저널 본문 | `JOURNAL#<저널 ID>` | 공통: `journalId`, `identityUserId`, `type`, `occurredAt`, `occurredLocalAt`, `occurredTimeZone`, `createdAt`, `updatedAt`(모두 S), `revision`(N). 삭제된 저널만: `deletedAt`(S). 투자: `assetName`, `action`, `reasoning`, `emotion`(S, `emotion`은 선택). 학습: `title`, `keyContent`(S), `openQuestions`(L, 원소는 S) |
| 활성 목록 | `OCC#<발생 시각>#<저널 ID>` | `journalId`, `type`(S) |
| 삭제 목록 | `DEL#<삭제 시각>#<저널 ID>` | `journalId`, `type`, `deletedAt`(S), `revision`(N) |
| 생성 멱등 기록 | `IDEM#journal.create.v1#<키>` | `identityUserId`, `operation`, `idempotencyKey`, `requestFingerprint`, `journalId`, `createdAt`(S) |
| 회고 본문 | `RETRO#<저널 ID>#<회고 ID>` | `retrospectiveId`, `journalId`, `createdAt`, `body`(S), `sourceRevision`(N), 선택: `outcomeObservation`, `decisionQuality`, `nextCheck`(S) |
| 회고 목록 | `RETROAT#<저널 ID>#<생성 시각>#<회고 ID>` | `retrospectiveId`(S) |
| 회고 멱등 기록 | `IDEM#journal.retrospective.append.v1#<저널 ID>#<키>` | `identityUserId`, `operation`, `idempotencyKey`, `journalId`, `retrospectiveId`, `createdAt`(S) |

### 크기 한계
DynamoDB 한도는 항목 400KB, `pk` 2,048바이트, `sk` 1,024바이트다. 아래는 요청 검증의 글자 수 제한에 글자당 최대 3바이트(UTF-8)를 곱한 값이다.

| 대상 | 최대 크기 | 계산 |
|---|---|---|
| 학습 저널의 글 | 33,360바이트 | (제목 120 + 핵심 내용 6,000 + 질문 10개 × 500) × 3 |
| 투자 저널의 글 | 12,360바이트 | (자산명 120 + 판단 근거 4,000) × 3 |
| 회고의 글 | 30,000바이트 | (본문 4,000 + 선택 필드 3개 × 2,000) × 3 |
| 가장 긴 `sk` | 202바이트 | 회고 멱등 기록, 멱등 키 128자 |
| `pk` | 773바이트 | `USER#` + 사용자 ID 256바이트가 모두 `%`나 `#`일 때의 3배 |

- 속성 이름, ID, 시각이 여기에 더해지지만 400KB와는 차이가 크다.
- 저장소는 길이를 다시 검사하지 않는다. 글자 수 제한은 API 요청 검증만 지킨다.
- 한 사용자의 자료는 모두 한 파티션 키에 모인다. 항목 수에는 코드의 상한이 없다.

## IAM 권한
앱이 실제로 보내는 요청만 허용한다. 트랜잭션은 안에 든 동작별로 권한이 필요하고, `TransactWriteItems`라는 별도 권한은 없다.

| 권한 | 쓰는 곳 |
|---|---|
| `dynamodb:GetItem` | 저널 상세, 쓰기 전 판정, 멱등 기록 확인, 회고 상세, readiness |
| `dynamodb:BatchGetItem` | 저널 목록과 회고 목록의 본문 읽기 |
| `dynamodb:Query` | 저널 목록, 삭제 목록, 회고 목록 |
| `dynamodb:PutItem` | 생성, 삭제·복구의 목록 항목, 회고 추가(모두 트랜잭션 안) |
| `dynamodb:UpdateItem` | 저널 수정·삭제·복구의 본문 갱신(트랜잭션 안) |
| `dynamodb:DeleteItem` | 삭제·복구 때 반대쪽 목록 항목 제거(트랜잭션 안) |
| `dynamodb:ConditionCheckItem` | 회고 추가 때 저널 상태 확인(트랜잭션 안) |

- 리소스는 이 테이블의 ARN 하나다. 색인이 없으므로 `/index/*`는 필요 없다.
- `Scan`, `DescribeTable`, 테이블 생성·변경 권한은 필요 없다. 앱은 테이블을 만들지 않는다.
- 단독 `PutItem`을 보내는 코드(`DynamoDbJournalIdempotencyRepositoryAdapter.save`)도 있지만 DynamoDB 모드의 요청 경로에서는 부르지 않는다. 필요한 권한은 위와 같다.
- 고객 관리 KMS 키를 고르면 그 키의 권한이 추가로 필요하다.

### 파티션 키로 더 좁힐 때
`dynamodb:LeadingKeys` 조건은 필수가 아니다. 둔다면 아래 두 값을 모두 허용해야 한다.
- `USER#*`: 모든 저널 자료
- `HEALTH#READINESS`: readiness 확인용 키. `pk`와 `sk`가 모두 이 값이며 저장된 항목은 없다. 막으면 새 인스턴스가 준비 상태가 되지 않는다.

조건은 아래 두 개를 함께 둔다.

```json
"Condition": {
  "ForAllValues:StringLike": { "dynamodb:LeadingKeys": ["USER#*", "HEALTH#READINESS"] },
  "Null": { "dynamodb:LeadingKeys": "false" }
}
```

- `StringLike`를 쓴다. `StringEquals`는 `USER#*`를 글자 그대로 비교하므로 저널 요청이 모두 거부된다.
- `Null` 조건을 빼지 않는다. `ForAllValues`는 요청에 키 값이 없으면 통과시키기 때문이다.

이 조건은 사용자끼리의 접근을 막지 못한다. 앱이 역할 하나로 모든 사용자의 자료를 읽기 때문이다. 사용자 구분은 앱이 한다.

## 설정값
| 이름 | 값 |
|---|---|
| `finance.journal.idempotency.dynamodb.table-name` | 만든 테이블 이름. 비면 기동 실패 |
| `finance.journal.idempotency.dynamodb.region` | 테이블 리전. 비면 기동 실패 |
| `finance.journal.idempotency.dynamodb.endpoint` | 비워 둔다. 로컬 시험용이다 |
| `finance.journal.read-store.dynamodb.max-unprocessed-retries` | 선택. 기본 3 |

아래 스위치 5개는 모두 켜거나 모두 꺼야 한다. 테이블을 만드는 작업에서는 켜지 않는다.
- `finance.journal.idempotency.store=dynamodb`
- `finance.journal.create-unit.dynamodb.enabled=true`
- `finance.journal.read-store.dynamodb.enabled=true`
- `finance.journal.mutation.dynamodb.enabled=true`
- `finance.journal.retrospective.dynamodb.enabled=true`

자격 증명 설정값은 없다. AWS SDK의 기본 순서로 찾으므로 실행 역할에 위 권한을 붙인다.

## 비용
금액은 **UNKNOWN**이다. 사용량을 측정하지 않았고 단가도 확인하지 않았다.

`월 비용 = 쓰기 단위 × 쓰기 단가 + 읽기 단위 × 읽기 단가 + 저장 GB × 저장 단가 + PITR 대상 GB × PITR 단가`

`J`는 저널 본문, `R`은 회고 본문의 크기(KB)다. `⌈ ⌉`는 올림이다. 트랜잭션 쓰기는 항목마다 1KB당 2단위, 강한 일관성 읽기는 4KB당 1단위로 계산했다.
수정·삭제·복구의 `J`는 변경 전과 후 중 큰 쪽이다.
작은 항목(목록, 멱등 기록)은 1KB 이하로 보았다. 사용자 ID가 길면 더 커질 수 있다.

| 요청 | 쓰기 단위 | 읽기 단위 |
|---|---|---|
| 저널 생성(새로 만들 때) | 2 × (⌈J⌉ + 2) | 1 |
| 저널 생성(이미 처리한 요청의 재전송) | 0 | 1 + ⌈J/4⌉ |
| 저널 수정 | 2 × ⌈J⌉ | ⌈J/4⌉ |
| 삭제·복구 | 2 × (⌈J⌉ + 2) | ⌈J/4⌉ |
| 회고 추가 | 2 × (⌈J⌉ + ⌈R⌉ + 2) | ⌈J/4⌉ + 1 |
| 저널 상세 | 0 | ⌈J/4⌉ |
| 회고 상세 | 0 | ⌈J/4⌉ + ⌈R/4⌉ |
| 삭제 목록 | 0 | 목록 Query |
| 저널 목록 | 0 | 목록 색인 Query + 읽은 본문마다 ⌈J/4⌉ |
| 회고 목록 | 0 | ⌈J/4⌉ + 목록 Query + 읽은 회고마다 ⌈R/4⌉ |

- 저널 목록은 Query 한 번에 목록 항목을 최대 100개(요청이 그보다 크면 요청 수만큼) 읽는다. 본문은 한 번에 최소 25개, 최대 100개를 읽으므로 요청한 수보다 많이 읽을 수 있다.
- 충돌 재시도(최대 8회)와 SDK 재전송은 단위를 더 쓴다. 조건에 져서 실패한 쓰기도 마찬가지다.
- 계산식은 실제 테이블에서 응답의 소비 용량으로 확인하지 않았다.

필요한 측정값: 요청 종류별 월 건수, `J`와 `R`의 평균과 분포, 목록 한 번에 읽는 본문 수, 충돌 재시도 비율, 총 저장량, 대상 리전의 단가.

## 지표와 경보
지표 이름과 경보 제안은 [`dynamodb-readstore-design.md`](dynamodb-readstore-design.md)의 "지표와 경보 제안"에 있다. 임계값과 받을 사람은 정해지지 않았다.

## 만들기 전 Owner 결정
1. 만들 환경과 테이블 이름, 리전
2. 암호화 키: AWS 소유 키 또는 고객 관리 키. 민감 필드 암호화 조건은 RPL-424에서 정한다. 고객 관리 키는 접근 통제와 감사가 쉬워지지만 비용과 키 권한 관리가 늘어난다
3. PITR 사용과 보관 기간
4. 삭제 방지 사용
5. 온디맨드 여부와 최대 처리량 값
6. `LeadingKeys` 조건을 둘지
7. 권한을 붙일 실행 역할

## 만든 뒤 확인 순서
확인을 위해 신뢰 정책이나 권한을 넓히지 않는다.

1. 테이블이 `ACTIVE`이고 키가 `pk`(S, 파티션), `sk`(S, 정렬)이며 색인과 TTL이 없는지 본다.
2. PITR, 삭제 방지, 암호화, 용량 설정이 결정한 값과 같은지 본다.
3. IAM 정책 시뮬레이터로 실행 역할이 이 테이블에 위 권한 7개를 허용받고 `Scan`은 거부되는지 본다. `LeadingKeys` 조건을 두었다면 키 값도 넣어 확인한다.
4. 실행 역할을 붙인 일회성 작업으로 `pk`와 `sk`가 모두 `HEALTH#READINESS`인 항목을 GetItem한다. 오류 없이 빈 결과가 나와야 한다. 그런 작업을 돌릴 수 없으면 앱 확인 때까지 미루고 "미실행"으로 기록한다.
5. 항목이 0개인지 아래 방법으로 확인하고 기록한다.

### 항목 수 확인 방법
관리자 역할로 강한 일관성 Scan(`Select=COUNT`, `ConsistentRead=true`)을 `LastEvaluatedKey`가 없을 때까지 돌려 합한다.
테이블 정보의 `ItemCount`는 늦게 갱신되므로 쓰지 않는다. 실행 역할에는 `Scan` 권한을 주지 않는다.

앱으로 하는 확인(readiness, 저널 API, 지표 수집)은 아직 할 수 없다. 허용 프로필을 여는 것은 별도 결정이다.

## 제거 방법
1. 스위치 5개를 모두 끄고, 켜져 있던 이전 인스턴스가 모두 종료됐는지 확인한다.
2. 실행 역할에서 이 테이블의 권한을 회수한다. 뒤늦은 쓰기를 막기 위해 항목을 세기 전에 한다.
3. 위 "항목 수 확인 방법"으로 0개인지 확인한다. 항목이 있으면 멈추고 Owner에게 묻는다. 스위치를 끄면 앱은 PostgreSQL로 돌아가지만, DynamoDB에만 저장된 저널은 보이지 않는다. 되돌려 옮기는 도구는 없다.
4. PITR이 꺼져 있으면 삭제하기 전에 백업을 만든다.
5. Terraform에서 삭제 방지를 끄고 적용한다.
6. 테이블을 제거하고 다시 적용한다.
