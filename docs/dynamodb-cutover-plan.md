# 저널 저장소 전환 계획: PostgreSQL에서 DynamoDB로 (RPL-607)

Finance가 PostgreSQL 없이 동작하게 되기까지의 검증 순서, 기존 저널 처리, 되돌리기, 승인 주체를 정한다.
이 문서는 계획이며 실행 승인이 아니다. 기본 저장소는 아직 PostgreSQL이고, DynamoDB 모드는 `local`·`test` 프로필에서만 기동한다.

| 다른 문서에 있는 내용 | 위치 |
|---|---|
| 저장 방식, 스위치 규칙, 지표와 경보 제안, 켜기 전 남은 조건 | [`dynamodb-readstore-design.md`](dynamodb-readstore-design.md) |
| 테이블, IAM 권한, 설정값, 테이블 확인과 제거 방법 | [`dynamodb-table-requirements.md`](dynamodb-table-requirements.md) |
| 저널 생성의 멱등 처리 | [`journal-idempotency-dynamodb.md`](journal-idempotency-dynamodb.md) |
| 회고 API 계약 | [`contracts/journal-filter-and-retrospective-v1.md`](contracts/journal-filter-and-retrospective-v1.md) |

## 단계와 승인 주체
앞 단계가 끝나야 다음으로 간다. PR 병합은 다음 단계의 실행 승인이 아니다.

5단계와 6단계의 선행 조건:
- 설계 문서의 ["켜기 전 남은 조건"](dynamodb-readstore-design.md#켜기-전-남은-조건)을 모두 닫았다(RPL-424 결정 포함). 단, 그중 프로필 허용은 5단계에서, 실제 환경 측정과 경보는 6단계에서 쓰기를 열기 전에 닫는다. 기존 자료 이관은 6단계 전환 순서에서 닫는다. 이전을 골랐다면 도구의 구현과 검수는 6단계 전에 끝낸다.
- 쓰기를 멈추는 방법과 허용 시간, PostgreSQL 쓰기를 막는 방법, 시험 저널을 비우는 방법은 6단계를 시작하기 전에 반드시 정한다.

| 단계 | 할 일 | 실행 | 승인 |
|---|---|---|---|
| 1 | 로컬에서 PostgreSQL 없이 이미지 검증 | 개발 담당 | 필요 없음 |
| 2 | DEV 테이블과 권한 생성, 확인 | 운영 담당 | Owner |
| 3 | DEV 기존 저널 건수 확인(읽기 전용) | 운영 담당 | Owner |
| 4 | 새로 시작할지 이전할지 결정 | - | Owner |
| 5 | DEV 프로필에서 DynamoDB 모드를 허용하는 코드 변경 | 개발 담당 | Owner |
| 6 | DEV 경보 생성, DEV 전환과 검증 | 운영 담당 | Owner |
| 7 | PostgreSQL 제거 | 운영 담당(자원), 개발 담당(코드) | Owner |
| 8 | 운영 환경 적용 | 별도 계획 | Owner |

## 검증 순서
로컬에서 먼저 하고, 6단계에서 DEV로 같은 순서를 반복한다. 하나라도 실패하면 멈춘다.

로컬은 `local` 프로필과 DynamoDB Local만 쓴다. PostgreSQL 접속 설정(`FINANCE_DB_*`)을 주지 않고 PostgreSQL 컨테이너도 띄우지 않는다.

1. **이미지 기동**: 이미지를 빌드해 스위치 5개를 모두 켜고 실행한다. 컨테이너가 `healthy`가 되고 오류 로그가 없어야 한다.
2. **readiness**: `/actuator/health/readiness`가 200과 `UP`이다. 테이블 이름이 틀리면 `UP`이 되지 않아야 한다.
3. **저널 API**

   | 요청 | 기대 |
   |---|---|
   | 생성, 같은 키로 재요청 | 201, 같은 저널 ID |
   | 같은 키, 다른 내용 | 409 |
   | 수정, 오래된 리비전으로 수정 | 200, 409 |
   | 삭제, 상세, 삭제 목록 | 200, 404, 목록에 있음 |
   | 복구, 목록 | 200, 목록에 있음 |

4. **회고 API**: 추가는 201이고, 같은 키로 다시 보내면 처음 응답과 같다.
5. **동시 수정**: 같은 리비전으로 동시에 10건을 수정하면 1건만 200이고 나머지는 409다. 같은 키로 동시에 10건을 생성하면 저널은 1개다.
6. **재시작 뒤 조회**: 앱만 재시작한다. 상세, 목록, 회고 목록의 응답이 재시작 전과 같아야 한다.
7. **지표**: `/actuator/prometheus`에 `ranikun_dynamodb_*`와 `ranikun_journal_idempotency_orphans_total`이 있다. `hikaricp_*`와 `ranikun_db_query_*`는 없다. 사용자 ID, 저널 ID, 테이블 이름도 없다.

DEV에서는 다음을 더 확인한다.
- 실제 로그인 경계를 거친 요청으로 저널을 만들고, 다른 사용자가 읽지 못하는지 본다.
- 충돌 재시도 비율과 지연을 잰다. DynamoDB Local은 실제 충돌과 스로틀을 재현하지 못한다.
- 경보가 실제로 울리고 받을 사람에게 가는지 본다.

### 로컬 실행 기록
| 날짜 | 범위 | 결과 |
|---|---|---|
| 2026-12-22 | 1~7번. `local` 프로필, DynamoDB Local 2.5.2, 메모리 768MB, CPU 1개 | 통과. 2번 중 틀린 테이블 이름은 확인하지 않음. 이미지는 실행 단계만 Dockerfile로 만들고 JAR은 호스트에서 빌드했다. 이미지 안에서 컴파일하는 단계는 빌드 환경의 인증서 문제로 확인하지 못했다 |

이때 쓴 환경 변수 이름이다. 스위치와 테이블 설정 이름에서 `-`는 빼고 적는다.

```text
FINANCE_JOURNAL_IDEMPOTENCY_STORE=dynamodb
FINANCE_JOURNAL_CREATEUNIT_DYNAMODB_ENABLED=true
FINANCE_JOURNAL_READSTORE_DYNAMODB_ENABLED=true
FINANCE_JOURNAL_MUTATION_DYNAMODB_ENABLED=true
FINANCE_JOURNAL_RETROSPECTIVE_DYNAMODB_ENABLED=true
FINANCE_JOURNAL_IDEMPOTENCY_DYNAMODB_TABLENAME=<테이블 이름>
FINANCE_JOURNAL_IDEMPOTENCY_DYNAMODB_REGION=<리전>
```

## DEV 기존 저널 건수 확인
- **실행 주체**: DEV DB 접근 권한이 있는 운영 담당. 앱이나 CI로 실행하지 않는다.
- **접속**: 읽기 권한만 있는 계정을 쓴다. 없으면 만들지 말고 Owner에게 묻는다.
- **결과 기록**: 건수를 이 저장소, PR, 공개 댓글에 적지 않는다. 비공개 이슈(RPL-607)에만 남긴다.
- **상태**: 실행하지 않음

건수만 센다. 사용자 ID와 저널 내용은 조회하지 않는다.

```sql
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '30s';

SELECT count(*) AS journals,
       count(*) FILTER (WHERE deleted_at IS NOT NULL) AS soft_deleted
FROM journals;

SELECT count(*) AS idempotency_records FROM journal_idempotency_records;

SELECT count(*) AS retrospectives FROM journal_retrospectives;

ROLLBACK;
```

- `deleted_at` 열이나 `journal_retrospectives` 테이블이 없다는 오류가 나면 V4나 V5 마이그레이션이 적용되지 않은 것이다. 마이그레이션을 적용하지 말고 그 사실을 기록한다.
- 0건 판정은 세 건수가 모두 0일 때만 한다. 삭제된 저널도 복구할 수 있으므로 자료로 센다.
- 이 건수는 결정을 위한 것이다. 전환 직전에 쓰기를 멈춘 뒤 다시 센다.

## 건수에 따른 선택
| 결과 | 선택 | 할 일 |
|---|---|---|
| 모두 0건 | 새로 시작 | 이전 작업 없이 빈 테이블로 전환한다 |
| 1건 이상 | 이전 | 이전 도구를 만들고 검증한 뒤 전환한다 |

1건 이상인데 자료를 버리고 새로 시작하려면 Owner가 따로 결정해야 한다. 이 계획의 기본 선택이 아니다.

### 두 선택에 공통인 전환 순서
PostgreSQL 모드와 DynamoDB 모드의 인스턴스가 동시에 쓰면 자료가 갈라진다. 순차 교체 배포를 쓰지 않는다.

1. 저널 쓰기를 멈추고 PostgreSQL 모드 인스턴스를 모두 종료한다.
2. 앱 계정의 PostgreSQL 쓰기 권한을 회수하거나 읽기 전용으로 바꾼다. DB 변경이므로 Owner가 승인하고 운영 담당이 실행한다. 앱 계정의 쓰기가 실제로 거부되는지 확인한다.
3. 건수를 다시 센다. 결정할 때의 전제와 다르면 멈춘다.
4. 이전을 골랐으면 옮기고 검증한다.
5. DynamoDB 모드로 배포해 위 검증 순서를 실행한다. 시험 저널은 시험용 사용자로만 만든다.
6. 시험 저널을 비운다. 시험용 사용자의 자료만 지운다. 담당과 방법은 "아직 정해지지 않은 것"에 있다.
7. 배포가 안정되고 자동 롤백 구간이 끝난 뒤에만 쓰기를 연다. 이 시점부터 되돌리기가 어려워진다.

2번이 필요한 이유: 배포 실패나 수동 롤백으로 PostgreSQL 모드의 이전 정의가 뜨면, 오류 없이 PostgreSQL에 저장해 자료가 갈라진다. 쓰기 권한이 없으면 저장이 실패해 바로 드러난다.
쓰기를 연 뒤에는 PostgreSQL 모드의 이전 정의로 롤백하지 않는다. 배포를 되돌려야 하면 DynamoDB 모드의 정의만 쓴다.

### 되돌리기
| 시점 | 새로 시작 | 이전 |
|---|---|---|
| 쓰기를 열기 전 | DynamoDB 모드 인스턴스를 모두 종료한다. 앱 계정의 PostgreSQL 쓰기 권한을 돌려준다(Owner 승인, 운영 담당 실행). 스위치 5개를 끄고 PostgreSQL 모드로 기동한다. 잃는 것은 시험 저널뿐이다 | 왼쪽과 같다. PostgreSQL 원본은 바뀌지 않았으므로 그대로 쓴다. 옮긴 자료는 다시 시도하기 전에 비운다 |
| 쓰기를 연 뒤 | PostgreSQL 모드로 롤백하지 않는다. 스위치를 끄면 그 뒤에 쓴 저널이 보이지 않는다. 되돌려 옮기는 도구는 없다. 쓰기를 멈추고 Owner가 정한다 | 왼쪽과 같다. PostgreSQL에는 전환 전 자료만 있고 전환 뒤의 수정·삭제가 없다 |

쓰기를 연 뒤의 문제는 되돌리기보다 DynamoDB 모드에서 고치는 것을 먼저 검토한다. 어느 쪽이든 두 저장소의 자료는 지우지 않는다.

### 이전을 고를 때 필요한 것
이전 도구는 없다. 별도 작업으로 만들고 독립 검수를 받는다. 최소 조건은 다음과 같다.
- PostgreSQL은 읽기만 한다. 두 번 실행해도 결과가 같아야 한다.
- 저널 ID, 리비전, 생성·수정·삭제 시각을 그대로 옮긴다.
- 저널 하나마다 본문과 목록 항목을 함께 만든다. 활성 저널은 `OCC#`, 삭제된 저널은 `DEL#`이다.
- 생성 멱등 기록과 회고의 세 종류 항목(본문, 목록, 멱등 기록)도 옮긴다. 빠뜨리면 전환 뒤의 재요청이 중복 저장된다.
- 종류별 건수와 저널별 내용이 원본과 같은지 비교한다. 기록에는 건수와 일치 여부만 남긴다.

## PostgreSQL을 제거해도 되는 조건
모두 확인되기 전에는 DB, 백업, 코드 중 어느 것도 지우지 않는다. 제거한 뒤에는 PostgreSQL 모드로 되돌릴 수 없다.

- [ ] DEV가 DynamoDB 모드로 검증 순서를 모두 통과했다.
- [ ] Owner가 정한 관찰 기간 동안 오류와 본문 없음 지표가 기준 안에 있었다. 기간과 기준은 전환 전에 정한다.
- [ ] 경보가 켜져 있고 받을 사람이 확인됐다.
- [ ] 테이블 복구를 한 번 해 보고 걸린 시간을 기록했다.
- [ ] 이전을 골랐다면 비교 결과가 모두 일치했다.
- [ ] PostgreSQL에 붙는 앱 인스턴스와 다른 사용자가 없다.
- [ ] PostgreSQL 마지막 백업을 만들어 다른 곳에 복원했고, 종류별 건수가 원본과 같았다. 보관 기간을 Owner가 정했다.
- [ ] 제거한 뒤에는 PostgreSQL 모드로 되돌리지 않는다는 것을 Owner가 승인했다.

위 조건을 채운 뒤 아래 순서로 제거한다. 단계마다 PR을 나눈다.
1. DynamoDB를 기본 저장소로 바꾸고 스위치 5개를 없앤다.
2. `.github/workflows/dev-release.yml`의 마이그레이션 게이트(`migration_path_regex`, `db_applied_sha`)를 정리한다. 마이그레이션 파일을 지우는 PR과 같은 PR이나 그 앞에서 한다. 파일만 먼저 지우면 게이트가 배포를 막는다. 이를 풀려고 적용하지 않은 채 확인 SHA 변수(`DB_APPLIED_SHA_FINANCE`)를 올리지 않는다.
3. PostgreSQL 어댑터, Flyway 마이그레이션, JPA·JDBC 의존성, JDBC 지표, `FINANCE_DB_*` 설정, Compose의 DB 설정을 뺀다. PostgreSQL을 쓰는 CI 시험도 함께 바꾼다.
4. PostgreSQL 의존성이 없는 이미지가 실제로 배포돼 있고 DB 연결이 0인지 확인한다. 병합이나 CI 성공으로 대신하지 않는다.
5. DB 자원을 제거한다.

## 아직 정해지지 않은 것
- DEV 기존 저널 건수와 그에 따른 선택
- 쓰기를 멈추는 방법과 허용 시간(6단계 전에 반드시 정한다). 앱에는 저널 쓰기만 막는 기능이 없다
- 앱 계정의 PostgreSQL 쓰기를 막는 방법(권한 회수 또는 읽기 전용). 6단계 전에 정한다
- 시험 저널을 비우는 담당과 방법. 6단계 전에 정한다. 시험용 사용자의 자료만 지운다. 앱에는 저널을 완전히 지우는 기능이 없고 실행 역할로 비우려고 권한을 넓히지 않는다
- 관찰 기간, 오류 기준, 경보를 받을 사람
- PostgreSQL 백업 보관 기간
- 운영 환경 계획
