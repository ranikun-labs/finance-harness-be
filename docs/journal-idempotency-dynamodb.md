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
이 플래그를 켜면 멱등성 기록은 DynamoDB에, 저널 행은 PostgreSQL에 써서 한 트랜잭션이 두 저장소로 갈라진다.
저널 행이 롤백돼도 멱등성 기록이 남을 수 있다. 따라서 아래가 끝나기 전에는 운영·DEV 프로필에서 절대 켜지 않는다.
- 저널 생성 단위(create unit) 포트 도입
- 저널 행과 멱등성 기록을 한 번의 TransactWriteItems로 쓰는 구현
(위 두 가지가 끝나면 이 조건과 프로필 제한을 같이 바꾼다.)

## 키·항목 설계
- PK `USER#<owner>`, SK `IDEM#<operation>#<key>`. TTL 없음.
- `%`와 `#`은 구성 요소마다 `%25`, `%23`으로 이스케이프해, 구분자 `#`이 있어도 서로 다른 (operation, key)가 같은 SK가 되지 않는다.
- 항목 속성: `identityUserId`, `operation`, `idempotencyKey`, `requestFingerprint`, `journalId`, `createdAt`(UTC, 마이크로초 고정 소수 자릿수 문자열).
- `createdAt`은 마이크로초로 절삭해 저장한다.
- `find`는 ConsistentRead GetItem이다. 알 수 없는 operation 이름도 거절하지 않는다.
- `save`는 `attribute_not_exists(pk)` 조건의 PutItem이다. 같은 키의 동시 쓰기 중 하나만 이기고, 나머지는 `JournalIdempotencyNamespaceViolationException`이 된다.

## 중복 판정
- `JournalIdempotencyNamespaceViolationException`(저장소 중립, `DataIntegrityViolationException` 하위)을 새로 두었다.
- `JournalIdempotencyConstraintViolationDetector`는 이 예외와 기존 Hibernate 제약 이름 판정을 모두 인정한다. Hibernate 분기의 동작은 바뀌지 않는다.
- DynamoDB 어댑터는 Hibernate 예외를 흉내 내지 않는다.

## 오류 처리
- SDK 예외는 원인(cause)을 붙이지 않고 오류 코드만 메시지에 넣는다. 키·항목 내용이 로그로 새지 않게 하기 위해서다.
- 스로틀링은 `TransientDataAccessResourceException`, 그 밖의 SDK 오류는 `DataAccessResourceFailureException`이다.

## 알려진 차이 (PostgreSQL과 다름, 재현하지 않음)
- `journal_id`의 유일성과 `journals` 외래키를 DynamoDB 어댑터가 강제하지 않는다. journal id는 서버가 만든 UUIDv7이라 충돌 가능성은 낮지만 이 어댑터만으로는 보장되지 않는다. 저널 행과 묶는 단일 트랜잭션 전환 때 다룬다.
- 시각은 마이크로초 이하를 버린다. PostgreSQL `timestamptz`의 반올림 규칙과 같은지는 아직 검증하지 않았다.

## 범위 밖
Flyway 마이그레이션, 테이블·Terraform 생성, 저널 본문·조회·회고 변경, TTL, 패키지 공개는 하지 않는다.
