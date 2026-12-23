# Journal 조회·변경 포트 DynamoDB 구현 메모 (RPL-566 설계, RPL-607 구현)

상태: 구현됨, 기본 꺼짐. 조회는 `finance.journal.read-store.dynamodb.enabled=true`, 수정·삭제·복구·삭제 목록은 `finance.journal.mutation.dynamodb.enabled=true`, 회고는 `finance.journal.retrospective.dynamodb.enabled=true`로만 켠다. 다섯 스위치(아래 "스위치 규칙")는 모두 함께만 켤 수 있다. 운영·DEV에서 켜지 않는다.

## 포트와 목적
`JournalReadStore`(application)는 상세·열린 질문·목록 3개 읽기만 제공한다. 모든 메서드가 `owner`를 인자로 받는다.
JDBC 구현이 기준이고, DynamoDB 구현은 `JournalReadStoreContractTests`를 서브클래스로 통과해야 한다.

## 채택한 키 방식: 기본 키 Query (GSI·LSI 없음)
| 항목 | PK | SK | 속성 |
|---|---|---|---|
| 본문 | `USER#<owner>` | `JOURNAL#<journalId>` | 상세 필드, 시각(고정폭 UTC 마이크로초), revision, openQuestions(L), 삭제 표시 `deletedAt` |
| 활성 목록 항목 | `USER#<owner>` | `OCC#<발생 시각 고정폭>#<journalId>` | journalId, type |
| 삭제 목록 항목 | `USER#<owner>` | `DEL#<삭제 시각 고정폭>#<journalId>` | journalId, type, revision, deletedAt |
| 멱등성 기록 | `USER#<owner>` | `IDEM#<operation>#<key>` | 기존 설계와 동일 |
| 회고 본문 | `USER#<owner>` | `RETRO#<journalId>#<retrospectiveId>` | retrospectiveId, journalId, createdAt, sourceRevision, body, 선택 필드 3개(없으면 속성도 없음) |
| 회고 시간순 목록 | `USER#<owner>` | `RETROAT#<journalId>#<생성 시각 고정폭>#<retrospectiveId>` | retrospectiveId |
| 회고 멱등 기록 | `USER#<owner>` | `IDEM#journal.retrospective.append.v1#<journalId>#<key>` | identityUserId, operation, idempotencyKey, journalId, retrospectiveId, createdAt |

- 목록은 같은 PK에서 `sk BETWEEN OCC# AND 커서` 역순 Query(ConsistentRead)로 읽는다. 목록 항목은 생성 트랜잭션에서 본문·기록과 함께 쓴다.
- 활성 저널은 `OCC#` 하나만, 삭제된 저널은 `DEL#` 하나만 가진다. 본문과 같은 트랜잭션으로만 바뀐다.
- 목록 항목을 읽은 뒤 본문을 BatchGetItem(ConsistentRead)으로 가져와 본문을 정본으로 삼는다. 본문이 없거나 `deletedAt`이 있으면 뺀다.
- 빠진 만큼 `LastEvaluatedKey`가 없을 때까지 다음 Query 페이지를 읽는다. Scan은 쓰지 않는다.
- type 필터는 목록 항목의 `type`으로 거른다(FilterExpression). 필터가 있어도 페이지 채우기 규칙은 같다.
- 왕복 횟수: Query 한 번은 최소 100건(요청 크기보다 작으면 100)을 읽고, BatchGetItem은 채워야 할 수만큼(최대 100건) 읽는다. 빠진 본문을 만난 뒤에는 한 번에 최소 25건(남은 후보가 적으면 그만큼)을 읽는다. 채워지면 멈춘다. 삭제 항목이 많아도 Query가 요청 크기만큼 반복되지 않는다. 호출 수 상한은 단위 시험으로 고정한다.
- UnprocessedKeys는 유한 횟수만, 요청 하나에서 합계 2초 안에서 재시도하고, 소진되면 실패한다. 부분 결과를 정상처럼 돌려주지 않는다.

### GSI·LSI와의 비교
| 기준 | 기본 키 Query(채택) | GSI | LSI |
|---|---|---|---|
| 생성 직후 일관성 | 생성 트랜잭션이 목록 항목을 함께 써서 강한 일관성 읽기가 가능하다 | 최종 일관성이라 생성 직후 목록에서 빠질 수 있다 | 기본 테이블과 같은 파티션이라 강한 일관성이 가능하지만 테이블 생성 때만 정의할 수 있다 |
| 쓰기 비용 | 목록 항목 1개가 추가된다 | GSI마다 쓰기가 증폭된다 | LSI 갱신에 쓰기 용량을 쓴다. 파티션 크기 한도(10GB)도 있다 |
| 테이블 변경 | 같은 테이블 안 항목 추가만 필요하다 | 색인 추가와 백필이 필요하다 | 테이블 생성 시 고정이라 되돌리기 어렵다 |
| 수정·삭제 부담 | 삭제·복구 때 목록 항목을 함께 바꿔야 한다(시각은 수정할 수 없다) | 색인 키 속성을 갱신하면 자동 반영된다 | 정렬 속성은 갱신할 수 있고 LSI도 함께 갱신된다(쓰기 용량 사용). 다만 테이블 생성 때만 정의할 수 있다 |

## 수정·삭제·복구·삭제 목록
`JournalMutationUnitPort`와 `JournalDeletedListPort`의 DynamoDB 구현이다. 삭제 목록 항목을 변경 구현이 쓰므로 스위치 하나로 함께 켠다.

| 동작 | 한 트랜잭션(TransactWriteItems)에 담는 쓰기 | 본문 조건 |
|---|---|---|
| 수정 | 본문 갱신 | 리비전 = 기대값, `deletedAt` 없음 |
| 삭제 | 본문에 `deletedAt` 기록, `OCC#` 삭제, `DEL#` 추가 | 리비전 = 기대값, `deletedAt` 없음 |
| 복구 | 본문의 `deletedAt` 제거, `DEL#` 삭제, `OCC#` 추가 | 리비전 = 기대값, `deletedAt` 있음 |

- 세 동작 모두 본문의 `revision`(+1)과 `updatedAt`을 함께 바꾼다.
- 발생 시각과 유형은 수정 계약에 없다. 그래서 수정은 목록 항목을 건드리지 않는다. 발생 시각 수정을 계약에 넣으려면 `OCC#` 교체를 같은 트랜잭션에 더해야 한다.
- 본문 `deletedAt`과 `DEL#` 키는 같은 마이크로초 값에서 만든다. 복구는 본문 값으로 같은 키를 다시 계산한다.
- 조건은 본문에만 건다. 목록 항목은 본문과 함께만 바뀌므로 본문 조건이 이기면 목록 쓰기도 유효하다.
- 삭제 목록은 `begins_with(sk, 'DEL#')` 역순 Query(ConsistentRead)다. 응답 필드가 항목에 모두 있어 본문을 읽지 않는다. 요청 수를 채우거나 `LastEvaluatedKey`가 없을 때 끝난다. 정렬은 PostgreSQL과 같이 삭제 시각, ID 내림차순이다.

### 실패와 재시도
- 본문 조건 실패와 `TransactionConflict`: 본문을 다시 읽어 처음부터 판정한다. 회고와 같이 최대 8회이고 사이에 무작위로 늘어나는 대기를 둔다. 계속 지면 일시 실패다.
- 스로틀로 취소된 트랜잭션: 아무것도 쓰이지 않았으므로 처음부터 다시 판정한다. 최대 3번이고 대기는 요청 하나에서 합계 2초 이내다. 생성도 같다. 계속되면 일시 실패다.
- 그 밖의 스로틀링(SDK가 이미 다시 보낸 뒤)과 처리 중(`TransactionInProgress`): 일시 실패다. 그 밖의 취소와 SDK 오류: 다시 시도하지 않고 실패한다.
- SDK 내부 재전송: 요청마다 `ClientRequestToken`을 붙여 두 번 적용되거나 자기 쓰기와 충돌하지 않게 한다.
- 호출자의 응답 유실 재시도: 이미 원하는 상태이고 현재 리비전이 기대값 + 1이면 성공이다. PostgreSQL과 같은 판정이며, 다른 요청이 같은 상태를 만든 경우와 구분하지 않는다. 수정의 재시도는 두 저장소 모두 리비전 충돌이다.
- 남의 저널은 다른 파티션에 있어 읽히지 않는다. 없는 저널과 같은 NotFound다.

### 기존 형식 항목
본문에만 `deletedAt`이 있고 `OCC#`이 남아 있는 항목은 활성 조회에서 빠지고(본문 확인), 복구도 된다. 단 `DEL#`이 없어 삭제 목록에는 나오지 않는다.
이 형식을 만드는 제품 경로는 없었고 저장된 데이터도 없으므로 보정 작업은 두지 않는다.

## 회고
추가는 TransactWriteItems 한 번이다. 저널 본문은 조건 확인만 하고 바꾸지 않는다.

| 순서 | 동작 | 조건 |
|---|---|---|
| 0 | 저널 본문 ConditionCheck | 리비전 = `sourceRevision`, `deletedAt` 없음 |
| 1 | 멱등 기록 Put | 같은 키 없음 |
| 2 | 회고 본문 Put | 같은 키 없음 |
| 3 | 목록 항목 Put | 같은 키 없음 |

- 판정 순서는 PostgreSQL과 같다: 저널 없음 → 같은 키의 기존 회고(내용이 같으면 재생, 다르면 키 재사용) → 리비전 충돌 → 추가. 내용 비교는 저장된 회고 본문과 직접 한다.
- 저널 조건 실패, 멱등 기록 조건 실패, `TransactionConflict`: 아무것도 쓰이지 않았으므로 다시 읽어 처음부터 판정한다. 최대 8회이고 사이에 무작위로 늘어나는 대기를 둔다. 계속 지면 일시 실패다.
- 키가 다른 동시 추가도 같은 저널 항목을 확인하므로 실제 DynamoDB에서는 충돌할 수 있다. 위 재시도로 모두 저장한다.
- 결과를 모르는 실패(응답 유실, `TransactionInProgress`)는 예외다. 추가나 재생으로 답하지 않는다. 같은 키로 다시 요청하면 저장됐을 때는 재생, 아닐 때는 추가된다.
- 목록은 저널이 활성인지 확인한 뒤 `RETROAT#<journalId>#` 역순 Query와 본문 BatchGetItem으로 읽는다(모두 ConsistentRead). 본문이 빠졌거나 `UnprocessedKeys`가 남으면 부분 결과 대신 실패한다.
- 저널이 삭제돼도 회고 항목은 그대로 두고 응답에서만 감춘다. 복구하면 다시 보인다.

### PostgreSQL과 다른 점
- PostgreSQL은 저널 행 잠금을 기다린다. DynamoDB는 정해진 횟수만 다시 시도하므로, 한 저널에 추가가 심하게 몰리면 일시 실패(500)가 날 수 있다. 이때 저장된 것은 없고 키도 쓰이지 않는다.
- 회고 ID의 유일성은 테이블 전체가 아니라 저널 안에서만 보장한다(서버가 만든 UUID).
- 길이 제약은 DB가 아니라 요청 검증만 지킨다.
- 저널을 물리 삭제할 때 회고를 함께 지우는 동작(`ON DELETE CASCADE`)은 없다. 저널을 물리 삭제하는 제품 경로가 없다. 만들 때는 회고 세 종류 항목도 지워야 한다.
- 생성 시각은 DB 시계가 아니라 애플리케이션 시계다. 서버 간 시계 차이만큼 목록 순서가 실제 저장 순서와 다를 수 있다.

## 응답 유실과 자동 재전송
- 생성·수정·삭제·복구·회고 추가는 모두 TransactWriteItems이고 요청마다 `ClientRequestToken`을 명시한다. 저장된 뒤 응답이 유실돼 SDK가 다시 보내도 같은 요청으로 처리된다.
- 토큰 없는 조건부 쓰기는 `DynamoDbJournalIdempotencyRepositoryAdapter.save`의 PutItem 하나다. 조건 실패 때 돌려받은 기존 항목이 자기 쓰기인지 비교한다. DynamoDB 생성 경로는 이 메서드를 부르지 않는다.

## 스위치 규칙
아래 다섯 값은 모두 켜거나 모두 꺼야 한다. 일부만 켜면 어느 방향이든 `JournalDynamoDbSwitchGuard`가 빈을 만들기 전에 기동을 거부하고 빠진 스위치를 알려 준다.
- `finance.journal.idempotency.store=dynamodb`
- `finance.journal.create-unit.dynamodb.enabled=true`
- `finance.journal.read-store.dynamodb.enabled=true`
- `finance.journal.mutation.dynamodb.enabled=true`
- `finance.journal.retrospective.dynamodb.enabled=true`

모두 켜도 `local`·`test` 프로필 밖에서는 기동을 거부한다(`JournalIdempotencyDynamoDbConfiguration`).
회고 API 공개 여부(`finance.journal.retrospectives.enabled`)는 저장소와 무관한 별도 설정이다.

## PostgreSQL 없이 기동
다섯 스위치를 모두 켜면 PostgreSQL 접속 설정이 없어도 기동하고 저널·회고 API 전체가 동작한다. 별도 스위치는 없고 `finance.journal.idempotency.store` 값에서 유도한다.

| PostgreSQL을 쓰는 곳 | DynamoDB 모드 |
|---|---|
| 데이터소스와 연결 풀 | `PostgresAutoConfigurationFilter`가 `DataSourceAutoConfiguration`을 뺀다 |
| Flyway, Hibernate, JPA 리포지토리, JdbcTemplate, 트랜잭션 관리자, 연결 풀 지표 | 데이터소스가 있을 때만 구성되므로 함께 빠진다 |
| PostgreSQL 어댑터 7개(`Jdbc...`, `Jpa...`) | `@ConditionalOnPostgresStore`로 등록하지 않는다 |
| JDBC 실행 시간 지표 | `@ConditionalOnPostgresStore`로 등록하지 않는다 |
| readiness의 `db` | `DynamoDbJournalStoreHealthIndicator`가 같은 이름으로 대신한다 |

- 저널 외 도메인(사용자 확인, 일반 분석, 공시 데이터)은 PostgreSQL을 쓰지 않는다. 스케줄러와 DB 세션 저장소도 없다.
- 트랜잭션 경계는 PostgreSQL 구현 안에만 있다. 서비스는 트랜잭션도 연결도 잡지 않는다.
- 기본 모드는 전과 같다. 접속 설정이 없으면 기동하지 않는다.

### readiness가 보는 것
DynamoDB 모드의 `db`는 저널 테이블을 GetItem으로 한 번 읽어 본 뒤 계속 정상으로 답한다.
- 첫 확인으로 테이블 이름·리전·권한이 틀린 배포가 트래픽을 받기 전에 걸러진다. 앱이 이미 쓰는 GetItem 권한만 쓴다. 파티션 키를 제한하는 IAM 조건을 둔다면 `HEALTH#READINESS` 키를 허용해야 한다.
- 확인 뒤에는 부르지 않는다. DynamoDB는 모든 인스턴스가 함께 쓰므로 일시 장애 때 모두 빼도 나아지지 않고 저널과 무관한 API까지 멈춘다.
- 대가: 기동 뒤에 생긴 DynamoDB 장애나 권한 회수는 readiness에 나타나지 않는다. 요청 오류율로 감시해야 한다.

## 시험
- `DynamoDbJournalReadStoreContractTests`(DynamoDB Local, Testcontainers)와 `JdbcJournalReadStoreTests`(PostgreSQL)가 같은 `JournalReadStoreContractTests`를 실행한다.
- 공통 시험: 사용자 격리(상세·열린 질문·목록), 남의 커서로 남의 항목이 안 보임, 모든 페이지를 끝까지 돌며 중복·누락 0, 같은 시각 다건(최상위 비트가 1인 UUID 포함), 마이크로초 시각, 삭제 항목이 많아도 페이지가 채워짐, type 필터와 커서.
- 수정·삭제·복구는 `JournalMutationUnitPortContractTests`, 삭제 목록은 `JournalDeletedListPortContractTests`를 PostgreSQL과 DynamoDB Local이 함께 통과한다. DynamoDB 쪽은 시험마다 본문과 목록 항목이 맞는지도 확인한다.
- 조회 계약은 삭제를 기존 형식으로 했을 때와 실제 삭제 경로로 했을 때 두 번 돌린다.
- `JournalDynamoDbLifecycleApiIntegrationTests`: PostgreSQL 컨테이너와 접속 설정 없이 스위치를 모두 켜고 기동, readiness, 저널·회고 API 전체 흐름을 확인한다.
- `StoreSelectionStartupTests`: 기본 모드에서 접속 설정이 없을 때, DynamoDB 모드에서 테이블 이름이 없을 때, 스위치 일부만 켰을 때 실제 애플리케이션이 기동하지 않는지 확인한다.
- `JournalServiceTransactionBoundaryIntegrationTests`: PostgreSQL 경로에서 뒤쪽 쓰기가 실패하면 앞쪽 쓰기도 되돌려지고, 서비스가 연결을 잡지 않는지 확인한다.
- 회고는 `JournalRetrospectivePortContractTests`를 PostgreSQL과 DynamoDB Local이 함께 통과한다. DynamoDB 쪽은 시험마다 회고 본문·목록·멱등 기록이 한 건씩 짝을 이루는지도 확인한다.
- 읽기와 쓰기 사이에 경쟁 변경을 실제로 커밋시키는 시험이 삭제 대 수정, 삭제 대 복구, 회고 추가 대 저널 삭제·수정에 있다.
- DynamoDB Local은 `TransactionConflict`를 내지 않는다. 충돌 재시도는 모의 클라이언트 시험(`...MappingTests`)으로만 확인했다.
- `DynamoDbJournalLostResponseTests`: 저장된 뒤 첫 응답을 버리고 SDK가 실제로 다시 보내게 해, 모든 쓰기가 자기 결과를 돌려주는지 확인한다.
- `DynamoDbJournalMetricsTests`: 결과 분류, SDK 재전송과 최종 결과의 구분, 충돌 재시도와 소진 집계, 식별자 미노출을 확인한다.
- 스위치 조합 시험(`JournalDynamoDbSwitchGuardTests`): 32개 조합 중 모두 켬과 모두 끔만 기동된다.
- Docker가 없는 환경에서는 Testcontainers 시험이 실패하며 CI에서 확인한다.

## 지표와 경보 제안
DynamoDB 모드에서만 등록한다. SDK 클라이언트의 인터셉터 하나(`DynamoDbJournalMetrics`)가 모든 호출을 기록하므로 어댑터는 호출마다 기록하지 않는다.
태그는 유한한 값만 쓴다. 사용자·저널 ID, 키, 테이블 이름, 예외 메시지는 태그와 로그에 남기지 않는다.

| 지표(Prometheus 이름) | 태그 | 뜻 |
|---|---|---|
| `ranikun_dynamodb_request_duration_seconds` | `operation`, `outcome` | 호출 하나의 최종 결과와 시간. SDK 내부 재시도와 대기를 포함한다 |
| `ranikun_dynamodb_request_retries_total` | `operation` | SDK가 같은 호출을 다시 보낸 횟수. 결국 성공한 호출도 센다 |
| `ranikun_dynamodb_conflict_retries_total` | `operation`(`edit`, `transition`, `append`) | 다른 쓰기에 져서 앱이 다시 판정한 횟수. 조건 실패와 `TransactionConflict`를 함께 센다 |
| `ranikun_dynamodb_conflict_exhausted_total` | `operation`(`create`, `edit`, `transition`, `append`) | 다른 쓰기에 져서 요청이 일시 실패(500)로 끝난 건수. `create`는 다시 시도하지 않으므로 한 번 지고 승자도 없을 때, 나머지는 8회 모두 졌을 때다 |
| `ranikun_dynamodb_throttle_retries_total` | `operation`(`create`, `edit`, `transition`, `append`, `journal_list`, `retrospective_list`) | 스로틀로 취소된 쓰기나 못 읽은 본문 때문에 앱이 다시 시도한 횟수. SDK가 스스로 다시 보낸 것은 세지 않는다 |
| `ranikun_dynamodb_throttle_results_total` | 위와 같은 `operation`, `outcome`(`success`, `exhausted`) | 위 스로틀을 만난 요청의 결과. 다시 시도해 성공했으면 `success`, 끝까지 막혀 일시 실패(500)로 끝났으면 `exhausted`다. 요청마다 한 번 세고, 스로틀 뒤에 다른 이유로 실패하면 세지 않는다 |
| `ranikun_dynamodb_batch_exhausted_total` | `operation`(`journal_list`, `retrospective_list`) | 재시도 뒤에도 `UnprocessedKeys`가 남아 목록 요청이 일시 실패(500)로 끝난 건수 |
| `ranikun_journal_idempotency_orphans_total` | `operation`(`create`, `append`, `retrospective_list`) | 기록은 있는데 본문이 없는 건수. `create`는 저널 생성의 멱등 기록(응답 404), `append`는 회고의 멱등 기록(500), `retrospective_list`는 회고 목록 항목(500)이다 |

- `outcome`: `success`, `condition_failed`, `conflict`, `throttled`, `timeout`, `error`. 앞의 셋은 호출 하나로는 오류가 아니다. 다만 요청의 성공을 뜻하지는 않는다. 아래 두 경우는 요청이 500으로 끝나도 호출은 앞의 셋으로 남으므로 소진 지표로 따로 센다.
  - `BatchGetItem`은 일부 키를 못 읽어도 `success`다. 못 읽은 키가 끝까지 남으면 `batch_exhausted`다.
  - 충돌에 져서 포기하면 호출은 `conflict`나 `condition_failed`다. 요청의 실패는 `conflict_exhausted`다.
- 취소된 트랜잭션에 사유가 섞이면 충돌, 조건 실패, 스로틀 순서로 하나만 고른다. 같은 토큰의 앞선 전송이 처리 중인 경우(`TransactionInProgress`)는 `error`다. SDK는 이것을 스로틀로 분류하지만 용량 부족이 아니라서 나눈다.
- `operation`: `get_item`, `batch_get_item`, `query`, `put_item`, `transact_write_items`, 그 밖은 `other`.
- readiness의 첫 확인도 `get_item`에 포함된다.
- 생성은 충돌해도 앱이 다시 시도하지 않는다. 그래서 `conflict_retries`에는 `create`가 없다.
- 소진, 앱의 스로틀 재시도, 본문 없음 지표는 0부터 내보낸다. 처음 나타난 값은 `increase()`가 증가로 보지 않기 때문이다.
- 경보를 만들 때 주의: 호출 지표의 `error`·`timeout`·`throttled`는 0부터 내보내지 않는다. 기동 뒤 첫 오류는 `increase()`에서 빠질 수 있다.

아래 경보는 **제안**이다. 실제 경보는 만들지 않았고, 임계값은 측정값이 아니라 시작점이다. 실제 트래픽을 본 뒤 정한다.

| 지표 | 조건(제안) | 의미 | 심각도(제안) |
|---|---|---|---|
| `..._request_duration_seconds_count` | 5분 동안 `error`와 `timeout`이 전체의 5% 초과이고 5건 이상 | DynamoDB 장애, 권한 회수, 테이블 설정 오류. readiness에는 나타나지 않는다 | 긴급 |
| 〃 | 5분 동안 `throttled` 5건 이상 | SDK 재시도로도 못 넘긴 용량 부족이나 특정 사용자 파티션 쏠림 | 주의 |
| `..._request_duration_seconds_bucket` | 10분 동안 `get_item`·`query` p95 100ms 초과, `transact_write_items` p95 250ms 초과 | 저장소 지연 증가 | 주의 |
| `..._request_retries_total` | 10분 동안 전체 호출의 5% 초과 | 아직 성공하지만 저장소나 네트워크가 불안정하다 | 주의 |
| `..._conflict_exhausted_total` | 10분 동안 1건 이상 | 사용자가 쓰기 실패를 봤다. 같은 저널이나 같은 멱등 키에 요청이 몰렸다 | 주의 |
| `..._batch_exhausted_total` | 10분 동안 1건 이상 | 사용자가 목록 조회 실패를 봤다. 읽기 용량 부족이나 파티션 쏠림을 의심한다. 호출 지표의 오류율에는 나타나지 않는다 | 주의 |
| `..._idempotency_orphans_total` | 1건 이상 | 함께 쓰인 본문이 사라졌다. 자료 손상이나 잘못된 이관을 의심한다 | 긴급 |

## 켜기 전 남은 조건
전환 검증 순서와 승인 주체는 [`dynamodb-cutover-plan.md`](dynamodb-cutover-plan.md)에 있다.

1. 운영 프로필은 아직 막혀 있다. `local`·`test` 밖에서는 기동하지 않는다. 허용은 아래 조건을 닫은 뒤 따로 결정한다. 조건마다 닫는 시점은 [전환 계획](dynamodb-cutover-plan.md#단계와-승인-주체)을 따른다.
2. 실제 DynamoDB에서 동시 회고 추가의 충돌 비율과 재시도 횟수를 측정하지 않았다. 지표는 있지만 측정값은 없다.
3. 기존 PostgreSQL 데이터는 옮기지 않는다(Owner 결정, 2026-12-23). DynamoDB로 만든 저널만 목록 항목이 있다. 전환 직전에 [옮길 데이터가 없음을 확인](dynamodb-cutover-plan.md#옮길-데이터가-없음을-확인하는-절차)한다.
4. 테이블, IAM 권한, 실제 경보가 없다. readiness는 기동 뒤 장애를 보지 않으므로 경보가 먼저 필요하다. 위 제안의 임계값과 받을 사람도 정해야 한다.
5. 키워드 검색용 색인은 이번 범위에서 제외했다.
6. 민감 필드 암호화 조건은 RPL-424에서 정한다.

## 미결
- 목록 항목 크기는 본문과 별개로 작다(journalId, type)이므로 400KB 한도 위험은 본문 쪽뿐이다.
- 파티션 하나에 저널이 무한히 쌓이는 경우의 성능은 실제 데이터 규모에서 다시 측정한다.
