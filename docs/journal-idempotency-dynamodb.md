# 저널 생성 멱등성 저장소 DynamoDB 어댑터 (RPL-566)

상태: 구현됨, 기본 꺼짐. 어떤 프로필에서도 켜지 않는다.

## 목적
Finance 저장소를 나중에 DynamoDB로 옮길 수 있도록 첫 단위로 `JournalIdempotencyRepository` 포트의 DynamoDB 어댑터를 둔다.
PostgreSQL(JPA)이 기준 구현으로 남고, 두 어댑터는 같은 포트 계약 테스트(`JournalIdempotencyRepositoryContractTests`)를 통과해야 한다.

## 선택 방법
| 설정 | 결과 |
|---|---|
| `finance.journal.idempotency.store` 미설정 또는 `jpa` | JPA 어댑터. DynamoDbClient 빈 없음. AWS 자격 증명·리전 불필요 |
| `dynamodb` | DynamoDB 어댑터와 DynamoDbClient 빈. `table-name`, `region` 필수. `endpoint`는 로컬 시험용 |

`dynamodb`는 `local` 또는 `test` 프로필에서만 기동된다. 다른 프로필(또는 프로필 없음)이면 기동이 실패하고 이유를 출력한다.

## 금지: 켜기 전 조건
`store=dynamodb`만 켜면 멱등성 기록은 DynamoDB에, 저널 행은 PostgreSQL에 써서 한 트랜잭션이 두 저장소로 갈라진다.
그래서 저널 DynamoDB 스위치는 모두 함께만 켤 수 있고, 일부만 켜면 기동이 실패한다(`dynamodb-readstore-design.md`의 "스위치 규칙").
- 저널 생성 단위(create unit) 포트: `JournalCreateUnitPort`, JPA 구현(`JpaJournalCreateUnitAdapter`), DynamoDB 구현(`DynamoDbJournalCreateUnitAdapter`)이 있다.
- DynamoDB 생성 단위 구현은 `finance.journal.create-unit.dynamodb.enabled=true`라는 **별도 명시 플래그** 뒤에만 등록된다. 기본값은 꺼짐이다.
- 아직 켜면 안 되는 이유: 저널과 회고의 DynamoDB 구현은 모두 있지만 기존 데이터 이관과 실제 환경 검증이 없다. 남은 조건은 `dynamodb-readstore-design.md`의 "켜기 전 남은 조건"이다.
- 멱등성 기록이 가리킨 본문이 없으면(데이터 불일치) 고정 코드 `journal_idempotency_orphan` 오류 로그와 `ranikun.journal.idempotency.orphans` 지표로 드러난다. 식별자는 남기지 않고 응답은 404 그대로다.
- 운영·DEV 프로필 허용은 이 PR에 없다. `store=dynamodb`는 여전히 `local`·`test`에서만 기동된다.

## 생성 단위 DynamoDB 구현 (RPL-607)
| 항목 | PK | SK | 비고 |
|---|---|---|---|
| 저널 본문 | `USER#<owner>` | `JOURNAL#<journalId>` | 속성: journalId, identityUserId, type(investment·study), occurredAt, occurredLocalAt, occurredTimeZone, createdAt, updatedAt, revision=0, 유형별 필드. 삭제 표시는 `deletedAt` |
| 멱등성 기록 | `USER#<owner>` | `IDEM#<operation>#<key>` | 위 "키·항목 설계"와 동일 |

- 세 Put(본문, 멱등성 기록, 목록 항목 `OCC#`)을 TransactWriteItems 한 번으로 쓴다. 세 항목 모두 `attribute_not_exists(pk)` 조건이다. 셋 다 남거나 셋 다 없다.
- 요청마다 `ClientRequestToken`을 붙인다. 저장된 뒤 응답이 유실돼 SDK가 다시 보내도 자기 기록을 동시 승자로 오해하지 않는다.
- 쓰기 전 같은 키를 ConsistentRead로 조회한다. 지문이 같으면 Replayed, 다르면 Conflict, 본문에 `deletedAt`이 있으면 `JournalDeletedException`이다.
- 재생 확인은 포트의 `requireActiveForReplay`다. 생성 재생과 동시 패자 복구(`JournalIdempotencyRecovery`)가 함께 쓴다. PostgreSQL은 행 잠금, DynamoDB는 본문 ConsistentRead로 판정한다. 없는 저널과 남의 저널은 둘 다 `JournalNotFoundException`이다.
- 취소 사유 해석(항목 0=본문, 1=기록, 2=목록): 기록 `ConditionalCheckFailed`는 동시 패자이므로 `JournalIdempotencyNamespaceViolationException`이다(서비스가 승자를 복구한다).
  본문 `ConditionalCheckFailed`는 journalId 충돌이다(일반 실패). `TransactionConflict`는 승자가 보이면 패자, 아니면 일시 실패다. `ThrottlingError`는 일시 실패다.
- 항목 크기: 본문 최대는 `JournalConstraints`(reasoning 4000자, keyContent 6000자, 질문 10개×500자)로 약 수십 KB라 400KB 한도 안에 든다.
- 저장 형식: `type`은 `JournalType.wireValue`(investment·study), `occurredAt`은 UTC 고정 자릿수(마이크로초), `occurredLocalAt`은 로컬 고정 자릿수 문자열이다. 데이터가 없는 지금 통일했다.
- journalId 유일성은 소유자 파티션 안에서만 보장한다. 파티션이 다르면 같은 id가 공존할 수 있다(서버 생성 UUIDv7이라 실제 충돌은 드물다).
- 민감 필드(reasoning, keyContent, openQuestions, title)는 **평문**으로 저장한다. PostgreSQL 기존 수준과 같고, 암호화는 RPL-424에서 다룬다.
- JPA 쪽 보강: `JpaJournalStore`는 같은 journalId 행이 있으면 `save`(merge)가 덮어쓰지 않도록 먼저 확인해 실패시킨다(트랜잭션 롤백).

## 공통 계약 시험
- `JournalCreateUnitPortContractTests`(추상): 신규 생성, 같은 요청 재생, 지문 다른 충돌, 삭제된 저널 재생 예외, 재생 확인(활성·삭제·없음·남의 저널)과 패자 복구, 중간 실패 시 둘 다 없음, 동시 생성 1승(패자는 예외 또는 Replayed, 재시도는 승자로 수렴).
- `JpaJournalCreateUnitPortContractIntegrationTests`: PostgreSQL(Testcontainers).
- `DynamoDbJournalCreateUnitPortContractTests`: DynamoDB Local(Testcontainers).
- `DynamoDbJournalCreateUnitAdapterMappingTests`: Docker 없이 모의 클라이언트로 취소 사유 해석과 재생 판정만 확인한다.

## 키·항목 설계
- PK `USER#<owner>`, SK `IDEM#<operation>#<key>`. TTL 없음.
- `%`와 `#`은 구성 요소마다 `%25`, `%23`으로 이스케이프해, 구분자 `#`이 있어도 서로 다른 (operation, key)가 같은 SK가 되지 않는다.
- 항목 속성: `identityUserId`, `operation`, `idempotencyKey`, `requestFingerprint`, `journalId`, `createdAt`(UTC, 마이크로초 고정 소수 자릿수 문자열).
- `createdAt`은 마이크로초로 절삭해 저장한다.
- `find`는 ConsistentRead GetItem이다. 알 수 없는 operation 이름도 거절하지 않는다.
- `save`는 `attribute_not_exists(pk)` 조건의 PutItem이고 `returnValuesOnConditionCheckFailure=ALL_OLD`를 붙인다. 같은 키의 동시 쓰기 중 하나만 이기고, 나머지는 `JournalIdempotencyNamespaceViolationException`이 된다.
- 자기 쓰기(응답 유실 재시도): 조건 실패 때 돌아온 기존 항목의 `journalId`와 `requestFingerprint`가 이번 요청과 같으면 예외 없이 성공한다. 다르면 중복 예외다.

## 중복 판정
- `JournalIdempotencyNamespaceViolationException`(저장소 중립, `DataIntegrityViolationException` 하위)을 새로 두었다.
- `JournalIdempotencyConstraintViolationDetector`는 이 예외와 기존 Hibernate 제약 이름 판정을 모두 인정한다. Hibernate 분기의 동작은 바뀌지 않는다.
- DynamoDB 어댑터는 Hibernate 예외를 흉내 내지 않는다.

## 오류 처리
- SDK 예외는 원인(cause)을 붙이지 않고 오류 코드만 메시지에 넣는다. 키·항목 내용이 로그로 새지 않게 하기 위해서다.
- 스로틀링은 `TransientDataAccessResourceException`, 그 밖의 SDK 오류는 `DataAccessResourceFailureException`이다.

## 알려진 차이 (PostgreSQL과 다름, 재현하지 않음)
- 자기 쓰기 예외: JPA는 같은 키 재삽입을 항상 유일 위반으로 처리하고 복구 경로가 승자를 재조회한다. DynamoDB는 같은 journalId·지문이면 `save`가 성공으로 끝난다(응답 유실 재시도 흡수). 결과는 같지만 `save`를 직접 부르는 호출자는 두 번째 호출에서 예외가 없다.
- 재생의 활성 확인: PostgreSQL은 행 잠금으로 트랜잭션이 끝날 때까지 삭제를 막는다. DynamoDB는 읽기만 하므로 활성 확인과 응답 사이에 다른 요청이 저널을 삭제하는 것을 막지 못한다.
- 기록 어댑터(`DynamoDbJournalIdempotencyRepositoryAdapter`) 단독으로는 `journal_id` 유일성과 `journals` 외래키를 강제하지 않는다. 생성 단위 구현은 본문 항목의 `attribute_not_exists`로 journalId 유일성을 함께 강제한다. 외래키 개념은 없다.
- 시각은 마이크로초 이하를 버린다. PostgreSQL `timestamptz`의 반올림 규칙과 같은지는 아직 검증하지 않았다.

## 범위 밖
Flyway 마이그레이션, 테이블·Terraform 생성, 저널 조회·수정·삭제·복구와 회고(`dynamodb-readstore-design.md`), 데이터 이관, TTL, 운영·DEV 프로필 허용, 패키지 공개는 하지 않는다.
