# 저널 저장소 전환 계획: PostgreSQL에서 DynamoDB로 (RPL-607)

Finance가 PostgreSQL 없이 동작하게 되기까지의 검증 순서, 옮길 데이터가 없음을 확인하는 방법, 되돌리기, 승인 주체를 정한다.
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
- 설계 문서의 ["켜기 전 남은 조건"](dynamodb-readstore-design.md#켜기-전-남은-조건)을 모두 닫았다(RPL-424 결정 포함). 단, 그중 프로필 허용은 5단계에서, 실제 환경 측정과 경보는 6단계에서 쓰기를 열기 전에 닫는다. 옮길 데이터가 없다는 확인은 6단계 전환 순서에서 한다.
- 쓰기를 멈추는 방법과 허용 시간, PostgreSQL 쓰기를 막는 방법, 시험 저널을 비우는 방법은 6단계를 시작하기 전에 반드시 정한다.

| 단계 | 할 일 | 실행 | 승인 |
|---|---|---|---|
| 1 | 로컬에서 PostgreSQL 없이 이미지 검증 | 개발 담당 | 필요 없음 |
| 2 | DEV 테이블과 권한 생성, 확인 | 운영 담당 | Owner |
| 3 | 테이블의 최대 처리량 확정과 비용 경보 | 운영 담당 | Owner |
| 4 | 새로 시작한다는 결정 | - | Owner(2026-12-23 결정됨. 이전하지 않음) |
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

## 옮길 데이터가 없음을 확인하는 절차
Owner가 2026-12-23에 기존 자료를 옮기지 않고 새로 시작하기로 정했다(RPL-607). 이전 프로그램은 만들지 않는다.
이 절은 전환할 때 옮겨야 할 자료가 없는지 확인하는 절차다. 데이터 삭제는 승인되지 않았다.

- **실행**: DEV DB 접근 권한이 있는 운영 담당. 앱이나 CI로 실행하지 않는다. 읽기 권한만 있는 계정을 쓰고, 없으면 만들지 말고 Owner에게 묻는다.
- **판정**: Owner
- **시점**: 두 번 센다. 쓰기를 멈추기 전에 미리 세어 자료가 있으면 멈추지 않은 상태에서 판별한다. 쓰기를 멈춘 뒤 DynamoDB 모드로 배포하기 전에 다시 세어 최종 판정한다.
- **기록**: 비공개 이슈(RPL-607)에만 남긴다. 건수를 이 저장소, PR, 공개 댓글에 적지 않는다.
- **상태**: 실행하지 않음

건수만 센다. 사용자 ID와 저널 내용은 조회하지 않는다.

```sql
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '30s';

SELECT 'journals' AS table_name, count(*) FROM journals
UNION ALL SELECT 'investment_journals', count(*) FROM investment_journals
UNION ALL SELECT 'study_journals', count(*) FROM study_journals
UNION ALL SELECT 'study_open_questions', count(*) FROM study_open_questions
UNION ALL SELECT 'journal_idempotency_records', count(*) FROM journal_idempotency_records
UNION ALL SELECT 'journal_retrospectives', count(*) FROM journal_retrospectives;

ROLLBACK;
```

| 표 | 내용 | DynamoDB에서 대신하는 항목 | 0건 또는 시험 자료 확인 |
|---|---|---|---|
| `journals` | 저널 공통, 삭제된 저널 포함 | `JOURNAL#`, `OCC#`, `DEL#` | [ ] |
| `investment_journals` | 투자 저널 본문 | `JOURNAL#` | [ ] |
| `study_journals` | 학습 저널 본문 | `JOURNAL#` | [ ] |
| `study_open_questions` | 학습 저널의 질문 | `JOURNAL#` | [ ] |
| `journal_idempotency_records` | 저널 생성 중복 방지 | `IDEM#journal.create.v1#` | [ ] |
| `journal_retrospectives` | 회고와 회고 추가 중복 방지 | `RETRO#`, `RETROAT#`, `IDEM#journal.retrospective.append.v1#` | [ ] |

- 모두 0건이면 그대로 진행한다.
- 1건이라도 있으면 멈추고 시험 자료인지 판별한다.
  - 방법: Owner가 시험용 사용자 ID 목록을 확정한다. 운영 담당은 `journals`에서 `identity_user_id`가 그 목록에 없는 행의 건수만 센다. 다른 표는 모두 저널에 딸려 있으므로 이것으로 충분하다. 저널 내용은 열어 보지 않고, ID 목록은 비공개 이슈에만 둔다.
  - 판정: 목록 밖의 건수가 0이면 시험 자료다. 최종 판정은 Owner가 한다.
  - 시험 자료로 판정되면 옮기지 않고 PostgreSQL에 그대로 둔 채 진행한다. 지우지 않는다.
- 목록 밖의 자료가 1건이라도 있거나 판별할 수 없으면 전환을 중단하고 Owner가 다시 정한다.
- 표가 없다는 오류가 나면 그 마이그레이션이 적용되지 않은 것이다. 마이그레이션을 적용하지 말고 그 사실을 기록한다. 없는 표를 빼고 나머지를 다시 센다.

## 전환 순서
PostgreSQL 모드와 DynamoDB 모드의 인스턴스가 동시에 쓰면 자료가 갈라진다. 순차 교체 배포를 쓰지 않으며, 두 저장소를 함께 운영하는 기간을 두지 않는다.

1. 저널 쓰기를 멈추고 PostgreSQL 모드 인스턴스를 모두 종료한다.
2. 앱 계정의 PostgreSQL 쓰기 권한을 회수하거나 읽기 전용으로 바꾼다. DB 변경이므로 Owner가 승인하고 운영 담당이 실행한다. 앱 계정의 쓰기가 실제로 거부되는지 확인한다.
3. 위 절차로 옮길 데이터가 없음을 확인한다.
4. DynamoDB 테이블의 항목이 0개인지 확인한다([확인 방법](dynamodb-table-requirements.md#항목-수-확인-방법)).
5. DynamoDB 모드로 배포해 위 검증 순서를 실행한다. 시험 저널은 시험용 사용자로만 만든다.
6. 시험 저널을 비운다. 시험용 사용자의 자료만 지운다. 담당과 방법은 "아직 정해지지 않은 것"에 있다.
7. 배포가 안정되고 자동 롤백 구간이 끝난 뒤에만 쓰기를 연다. 이 시점부터 되돌리기가 어려워진다.

### DEV에서 쓰기를 멈추는 방법 (제안)
1번에 쓸 방법의 제안이다. 정해지지 않았고 실행 승인도 아니다.

**제안: Finance 서비스의 실행 수를 0으로 둔다.** 앱에 저널 쓰기만 막는 기능이 없으므로 앱 전체를 멈춘다. 그동안 저널 조회와 분석 API도 쓸 수 없다.

인프라 코드로 확인한 것(실제 DEV 상태는 조회하지 않았다):
- 요청이 없으면 실행 수를 0으로 내리는 자동 종료가 설정 파일에는 켜져 있다. 실제 켜짐 여부 확인이 필요하다. Terraform은 실행 수의 변경을 되돌리지 않는다.
- **0으로 두는 것만으로는 부족하다.** 사용자 요청이 오면 꺼진 서비스를 1로 되돌리는 자동 기동 기능이 설정 파일에 켜져 있다. 실제 켜짐 여부 확인이 필요하다.
- 실행 수가 0일 때 배포하면 새 정의만 등록되고 앱은 뜨지 않는다. 그 뒤 자동 기동이 일어나면 새 정의로 뜬다.

순서:
1. Finance의 자동 배포를 멈추고, 진행 중인 배포가 끝났는지 확인한다.
2. 자동 기동이 Finance를 켜지 못하게 막는다. 이 기능은 다른 제품도 함께 쓰므로 Finance만 대상에서 빼는 것을 먼저 검토한다. 방법은 운영 담당이 정한다.
3. 실행 수를 0으로 바꾸고, 실행 중이거나 시작 중인 작업이 0인지 확인한다.
4. 요청을 한 번 보내 다시 켜지지 않는지 확인한다.
5. 위 전환 순서의 2번(PostgreSQL 쓰기 권한 회수)을 이어서 한다. 자동 기동을 막는 데 실패해도 자료가 갈라지지 않게 하는 두 번째 장치다.
6. DynamoDB 모드의 검증이 끝나면 자동 기동과 자동 배포를 되돌린다. 등록된 최신 정의가 DynamoDB 모드인지 먼저 확인한다.

남는 문제:
- 전환 순서의 5번에서 검증하려고 앱을 켜면 다른 사용자도 쓸 수 있다. 실행 수 0은 이 구간을 막지 못한다. 시험용 사용자만 통과시키는 방법을 따로 정한다.
- 검증 중에 요청이 뜸하면 자동 종료가 앱을 끌 수 있다. 실제로 켜져 있으면 검증하는 동안 멈춘다.

### PostgreSQL 쓰기를 먼저 막는 이유
전환 순서의 2번이 필요한 이유: 배포 실패나 수동 롤백으로 PostgreSQL 모드의 이전 정의가 뜨면, 오류 없이 PostgreSQL에 저장해 자료가 갈라진다. 쓰기 권한이 없으면 저장이 실패해 바로 드러난다.
쓰기를 연 뒤에는 PostgreSQL 모드의 이전 정의로 롤백하지 않는다. 배포를 되돌려야 하면 DynamoDB 모드의 정의만 쓴다.

### 되돌리기
| 시점 | 방법 |
|---|---|
| 쓰기를 열기 전 | DynamoDB 모드 인스턴스를 모두 종료한다. 앱 계정의 PostgreSQL 쓰기 권한을 돌려준다(Owner 승인, 운영 담당 실행). 스위치 5개를 끄고 PostgreSQL 모드로 기동한다. 잃는 것은 시험 저널뿐이다 |
| 쓰기를 연 뒤 | PostgreSQL 모드로 롤백하지 않는다. 스위치를 끄면 그 뒤에 쓴 저널이 보이지 않고, 되돌려 옮기는 도구는 없다. DynamoDB 모드에서 고치는 것을 먼저 검토하고, 안 되면 쓰기를 멈추고 Owner가 정한다 |

어느 쪽이든 두 저장소의 자료는 지우지 않는다.

## PostgreSQL 제거
전환 검증이 통과하면 오래 함께 두지 않고 바로 제거를 시작한다. 이 문서와 지금까지의 PR은 PostgreSQL 코드를 지우지 않았다.

### 시작 조건
- [ ] DEV가 DynamoDB 모드로 검증 순서를 모두 통과했고 쓰기를 열었다.
- [ ] 경보가 켜져 있고 받을 사람이 확인됐다.
- [ ] 테이블 복원을 한 번 해 보고 걸린 시간을 기록했다.
- [ ] PostgreSQL 모드로 되돌리지 않는다는 것을 Owner가 승인했다.

### 순서와 시점
단계마다 PR을 나눈다. 1~3번의 코드는 되돌릴 수 있지만, 쓰기를 연 뒤에는 되돌린 코드를 PostgreSQL 모드로 배포하지 않는다. 5번은 되돌릴 수 없다.
전환 때 막은 앱 계정의 PostgreSQL 쓰기는 5번에서 DB를 제거할 때까지 풀지 않는다.

| 순서 | 할 일 | 시점 |
|---|---|---|
| 1 | 기본값을 DynamoDB로 바꾼다 | 시작 조건을 채운 직후 |
| 2 | 스위치 5개와 저장소 선택 코드(`@ConditionalOnPostgresStore`, `PostgresAutoConfigurationFilter`)를 PostgreSQL 어댑터·의존성과 함께 없앤다. 대상은 PostgreSQL 어댑터와 엔티티, JPA·JDBC·Flyway·드라이버 의존성, JDBC 지표, `FINANCE_DB_*` 설정, Compose와 CI의 DB다. PostgreSQL로만 확인하던 계약 시험은 DynamoDB 쪽에 같은 시험이 있는지 본 뒤 지운다 | 1번이 DEV에 배포된 뒤 |
| 3 | Flyway 마이그레이션 파일(V1~V5)과 `.github/workflows/dev-release.yml`의 마이그레이션 게이트(`migration_path_regex`, `db_applied_sha`)를 같은 PR에서 없앤다 | 2번이 배포된 뒤 |
| 4 | PostgreSQL 의존성이 없는 이미지가 실제로 배포돼 있고 DB에 붙는 앱과 다른 사용자가 0인지 확인한다. 병합이나 CI 성공으로 대신하지 않는다 | 3번이 배포된 뒤 |
| 5 | 앱 계정과 DB를 제거한다. 마지막 스냅샷을 남길지, 얼마나 보관할지 Owner가 정한다 | 4번을 확인하고 Owner가 삭제를 따로 승인한 뒤 |

- 마이그레이션 파일만 먼저 지우면 게이트가 배포를 막는다. 이를 풀려고 적용하지 않은 채 확인 SHA 변수(`DB_APPLIED_SHA_FINANCE`)를 올리지 않는다.
- 워크플로 변경은 Owner 확인 대상이다.

## 아직 정해지지 않은 것
- 쓰기를 멈추는 방법과 허용 시간(6단계 전에 반드시 정한다). 방법은 [서비스 실행 수를 0으로 두는 안](#dev에서-쓰기를-멈추는-방법-제안)을 제안했다. 검증하는 동안 시험용 사용자만 통과시키는 방법도 함께 정한다
- 앱 계정의 PostgreSQL 쓰기를 막는 방법(권한 회수 또는 읽기 전용). 6단계 전에 정한다
- 시험 저널을 비우는 담당과 방법. 6단계 전에 정한다. 시험용 사용자의 자료만 지운다. 앱에는 저널을 완전히 지우는 기능이 없고 실행 역할로 비우려고 권한을 넓히지 않는다
- 복구 목표(RPO, RTO). 테이블의 최대 처리량은 [처리량 대조](dynamodb-table-requirements.md#처리량-대조)의 대안 중에서 고른다
- 경보를 받을 사람과 임계값
- PostgreSQL 마지막 스냅샷을 남길지와 보관 기간
- 운영 환경 계획
