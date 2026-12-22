# Journal 조회 포트 DynamoDB 구현 메모 (RPL-566 설계, RPL-607 구현)

상태: 구현됨, 기본 꺼짐(`finance.journal.read-store.dynamodb.enabled=true`로만 켠다). 운영·DEV에서 켜지 않는다.

## 포트와 목적
`JournalReadStore`(application)는 상세·열린 질문·목록 3개 읽기만 제공한다. 모든 메서드가 `owner`를 인자로 받는다.
JDBC 구현이 기준이고, DynamoDB 구현은 `JournalReadStoreContractTests`를 서브클래스로 통과해야 한다.

## 채택한 키 방식: 기본 키 Query (GSI·LSI 없음)
| 항목 | PK | SK | 속성 |
|---|---|---|---|
| 본문 | `USER#<owner>` | `JOURNAL#<journalId>` | 상세 필드, 시각(고정폭 UTC 마이크로초), revision, openQuestions(L), 삭제 표시 `deletedAt` |
| 목록 항목 | `USER#<owner>` | `OCC#<발생 시각 고정폭>#<journalId>` | journalId, type |
| 멱등성 기록 | `USER#<owner>` | `IDEM#<operation>#<key>` | 기존 설계와 동일 |

- 목록은 같은 PK에서 `sk BETWEEN OCC# AND 커서` 역순 Query(ConsistentRead)로 읽는다. 목록 항목은 생성 트랜잭션에서 본문·기록과 함께 쓴다.
- 목록 항목을 읽은 뒤 본문을 BatchGetItem(ConsistentRead)으로 가져와 본문을 정본으로 삼는다. 본문이 없거나 `deletedAt`이 있으면 뺀다.
- 빠진 만큼 `LastEvaluatedKey`가 없을 때까지 다음 Query 페이지를 읽는다. Scan은 쓰지 않는다.
- type 필터는 목록 항목의 `type`으로 거른다(FilterExpression). 필터가 있어도 페이지 채우기 규칙은 같다.
- 왕복 횟수: Query 한 번은 최소 100건(요청 크기보다 작으면 100)을 읽고, BatchGetItem은 후보 100건마다 한 번이다. 삭제 항목이 많아도 Query가 요청 크기만큼 반복되지 않는다. 호출 수 상한은 단위 시험으로 고정한다.
- UnprocessedKeys는 유한 횟수만 재시도하고, 소진되면 실패한다. 부분 결과를 정상처럼 돌려주지 않는다.

### GSI·LSI와의 비교
| 기준 | 기본 키 Query(채택) | GSI | LSI |
|---|---|---|---|
| 생성 직후 일관성 | 생성 트랜잭션이 목록 항목을 함께 써서 강한 일관성 읽기가 가능하다 | 최종 일관성이라 생성 직후 목록에서 빠질 수 있다 | 기본 테이블과 같은 파티션이라 강한 일관성이 가능하지만 테이블 생성 때만 정의할 수 있다 |
| 쓰기 비용 | 목록 항목 1개가 추가된다 | GSI마다 쓰기가 증폭된다 | LSI 갱신에 쓰기 용량을 쓴다. 파티션 크기 한도(10GB)도 있다 |
| 테이블 변경 | 같은 테이블 안 항목 추가만 필요하다 | 색인 추가와 백필이 필요하다 | 테이블 생성 시 고정이라 되돌리기 어렵다 |
| 수정·삭제 부담 | 시각 수정이나 삭제 때 목록 항목을 함께 갱신해야 한다 | 색인 키 속성을 갱신하면 자동 반영된다 | 정렬 속성은 갱신할 수 있고 LSI도 함께 갱신된다(쓰기 용량 사용). 다만 테이블 생성 때만 정의할 수 있다 |

## 시험
- `DynamoDbJournalReadStoreContractTests`(DynamoDB Local, Testcontainers)와 `JdbcJournalReadStoreTests`(PostgreSQL)가 같은 `JournalReadStoreContractTests`를 실행한다.
- 공통 시험: 사용자 격리(상세·열린 질문·목록), 남의 커서로 남의 항목이 안 보임, 모든 페이지를 끝까지 돌며 중복·누락 0, 같은 시각 다건(최상위 비트가 1인 UUID 포함), 마이크로초 시각, 삭제 항목이 많아도 페이지가 채워짐, type 필터와 커서.
- 시작 거부 시험(`DynamoDbJournalReadStoreStartupTests`): 조회만 켬, 생성만 있고 멱등 저장소가 다름, 멱등 저장소만 있고 생성이 꺼짐은 거부한다. 모두 켬은 성공하고, 기본값은 꺼짐이다.
- Docker가 없는 환경에서는 Testcontainers 시험이 실패하며 CI에서 확인한다.

## 켜기 전 남은 조건
1. 조회 경로만 DynamoDB로 바뀌었다. 수정·삭제·회고·삭제 목록(`deletedList`)은 아직 PostgreSQL을 읽는다. 이 경로들이 옮겨지기 전에는 켜지 않는다. 켜면 DynamoDB에 있는 저널이 다른 경로에서 보이지 않는다.
   - 삭제 목록은 저장소 포트(`JournalDeletedListPort`)로 분리했고 구현은 PostgreSQL뿐이다. 조회 스위치를 켜도 삭제 목록은 PostgreSQL을 읽는다. DynamoDB 키는 아직 정하지 않았다.
   - 회고는 저장소 포트(`JournalRetrospectivePort`)로 분리했고 구현은 PostgreSQL뿐이다. DynamoDB 키 설계는 아직 정하지 않았다.
2. 시각 수정이 생기면 목록 항목 `OCC#...`를 함께 다시 써야 한다(삭제 후 쓰기, 한 트랜잭션). 현재는 수정 경로가 없다.
3. 삭제 시 목록 항목 제거는 수정·삭제 전환 단계의 몫이다. 현재는 본문 `deletedAt`으로만 제외하므로, 삭제 항목이 많으면 한 번에 읽는 양이 늘어난다.
4. 기존 PostgreSQL 데이터의 이관은 없다. DynamoDB로 만든 저널만 목록 항목이 있다.
5. 키워드 검색용 색인은 이번 범위에서 제외했다.
6. 민감 필드(reasoning, keyContent, 질문, 제목)는 평문이다. 암호화는 RPL-424에서 다룬다.

## 미결
- 목록 항목 크기는 본문과 별개로 작다(journalId, type)이므로 400KB 한도 위험은 본문 쪽뿐이다.
- 파티션 하나에 저널이 무한히 쌓이는 경우의 성능은 실제 데이터 규모에서 다시 측정한다.
