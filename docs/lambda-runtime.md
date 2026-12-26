# Lambda 실행 산출물 (RPL-637)

## 한 줄 요약
ECS 배포는 그대로 두고, 같은 코드를 AWS Lambda에서 실행할 수 있는 zip을 만든다. 아직 AWS에 올리거나 트래픽을 옮기지 않았다.

## 무엇이 바뀌었나
- `lambda` 소스 세트, `lambdaTest` 시험, `lambdaZip` 작업을 `build.gradle.kts`에 추가했다.
- Lambda 전용 라이브러리(`aws-serverless-java-container-springboot4` 3.0.6, `aws-lambda-java-core` 1.4.1)는 `lambda*` 구성에만 있다. main, bootJar, Docker 이미지의 의존성은 바뀌지 않는다.
- 핸들러: `labs.ranikun.finance.lambda.StreamLambdaHandler::handleRequest`. API Gateway REST API(payload 1.0) 이벤트를 받는다.
- `lambda` 프로필 설정은 `src/lambda/resources/application-lambda.yml`에만 있다(zip에만 들어간다).
- `FinanceTrustedContextConfiguration`의 `@Profile`에 `lambda`를 더했다. 필터 로직은 바뀌지 않았다.

## 실행 설정 (Lambda 프로필이 바꾸는 것)
| 항목 | 값 | 이유 |
|---|---|---|
| DB | PostgreSQL 그대로 (`FINANCE_DB_*`) | 저장소 기본값을 바꾸지 않는다 |
| Flyway | 끔 (`spring.flyway.enabled: false`) | 시작할 때 스키마를 바꾸지 않는다. 마이그레이션은 ECS 파이프라인이 맡는다 |
| Hibernate | `ddl-auto: validate` 유지 | 스키마가 엔티티와 다르면 기동을 실패시킨다 |
| Hikari 최대 연결 | 2 기본, `FINANCE_DB_POOL_MAX_SIZE`로 조정 (`maximum-pool-size`) | Lambda 실행 환경 하나는 요청을 한 번에 하나만 처리한다. 2면 충분하다. 총 연결 수는 실행 환경 수 × 2이므로 함수 예약 동시성으로 상한을 건다 |
| Hikari 최소 유휴 | 0 (`minimum-idle`), 유휴 종료 60초, 최대 수명 10분 | 쓰지 않는 실행 환경이 연결을 잡고 있지 않게 한다 |
| 관리 기능 | 끔 (`management.server.port: -1`, DISABLED) | Lambda에는 ECS식 상태 검사가 없다. 인증 없이 열리는 관리 경로를 만들지 않는다. 포트 -1이면 Boot가 관리 주소 검사도 하지 않는다 |
| 상태·지표 경로 | `/actuator/health`, `/info`, `/prometheus`, 없는 경로 모두 403(`untrusted_finance_context`, 공개 경로가 아니므로 신원 검사에서 거절) | 상태나 지표를 API Gateway로 내보내지 않는다. 기동과 DB 연결은 업무 요청(쓰기 후 읽기)으로 확인한다 |
| 관리 주소 | 기본 설정(127.0.0.1)을 그대로 둠 | 포트가 -1이면 주소 검사가 실행되지 않는다. ECS 설정은 바꾸지 않는다 |
| 신뢰 봉투 | `finance.auth.mode=trusted-context`, 비밀은 `APP_PROTECTED_VALUE_REFS`로 주입 | ECS(dev 프로필)와 같은 `X-Finance-*` 검증 |

## 시작 방법 (로컬)
- 시험: `./gradlew lambdaTestTask` (Docker 필요. `lambdaTest`라는 이름은 소스 세트 작업과 겹쳐 모호하므로 쓰지 않는다. Testcontainers로 PostgreSQL 18.4를 띄운다)
- zip: `./gradlew lambdaZip` → `build/distributions/finance-harness-be-lambda-<버전>.zip`
- 시험은 PostgreSQL 스키마를 먼저 Flyway로 적용한 뒤 핸들러를 호출한다. Lambda 자체는 마이그레이션을 실행하지 않는다.

## 크기 (측정값, 이 브랜치 기준)
- 압축 zip: 약 72.0 MB (71,995,519 바이트)
- 압축 해제: 약 81.0 MB (81,033,940 바이트, 588개 파일). 제한 250 MB 안이다.
- CI는 압축 해제 크기가 250 MB 미만인지 확인한다.
- AWS 콘솔 직접 업로드 한도(압축 50 MB, 공식 한도 재확인 필요)를 넘는다. 배포는 S3 경유로 해야 한다.

## 비밀값 로딩 (RPL-637 후속)
- 고정 계약: 환경변수 `APP_PROTECTED_VALUE_REFS` = JSON 객체 `{"<Spring 속성 이름>": "<Secrets Manager ARN>" 또는 "<ARN>#<JSON 키>"}`.
- 읽기는 시작 시점에 한다(`ProtectedValueEnvironmentPostProcessor`, lambda 산출물에만 있음). 같은 비밀은 한 번만 조회하고, 읽은 값은 가장 높은 우선순위로 들어간다.
- 필수 속성: `finance.auth.trusted-context.service-secret`, `spring.datasource.password`. 하나라도 선언이 없으면 시작하지 않는다.
- 오류(JSON 아님, 빈 값, 잘못된 참조, 키 없음, 권한 거절, 시간 초과)는 시작을 멈추고, 오류 문구에는 속성 이름과 짧은 사유만 남긴다. 값·ARN·응답 본문은 남기지 않는다.
- 제한 시간: 비밀 읽기 단계 전체가 5초(`TOTAL_READ_BUDGET`)를 공유한다. 호출마다 남은 시간을 그 호출의 제한으로 넘기고, 시도당 2초를 넘지 않는다. SDK의 호출 제한은 재시도를 포함하므로 재시도도 같은 남은 시간 안에서 끝난다. 각 호출 전후에 예산을 확인해 넘으면 시작을 멈춘다. 클라이언트 생성 시간은 이 예산 밖이다.
- 중복 키: `APP_PROTECTED_VALUE_REFS`에 같은 속성 이름이 두 번 나오면 시작을 거절한다(오류 문구에 키 이름·값 없음).
- Lambda에서는 평문 환경변수 `FINANCE_TRUSTED_CONTEXT_SERVICE_SECRET`를 쓰지 않는다(ECS의 dev 프로필은 여전히 쓴다).

## SSM Parameter Store 참조 (RPL-636)
- `APP_PROTECTED_VALUE_REFS`의 참조는 두 가지다. Secrets Manager `arn:aws:secretsmanager:...[#키]`, 또는 SSM `arn:aws:ssm:<리전>:<12자리 계정>:parameter/ranikun/<env>/<service>/<key>`.
- SSM 참조에는 `#키`가 없다. 값 1개당 SecureString 파라미터 1개다. 형식이 맞지 않으면(`#키` 포함, 다른 경로) 시작을 거절한다.
- 읽기: GetParameters, WithDecryption=true. 같은 리전의 같은 이름은 한 번만 조회하고, 한 번에 최대 10개씩 나눈다. 응답은 요청 순서가 아니므로 이름으로 대응시킨다.
- 거절(시작 중단, 오류에는 속성 이름과 사유만): InvalidParameters에 있음, 응답에 없음, SecureString이 아님(String 등), 빈 값, `PLACEHOLDER`로 시작하거나 `REPLACE_ME`인 자리표시 값, 권한 거절·시간 초과 등 읽기 실패.
- 제한 시간: Secrets Manager와 SSM 읽기가 전체 5초 예산을 공유한다. 호출 전후에 예산을 확인하고, 넘으면 시작을 멈춘다.
- 계정 확인: 요청은 참조 ARN 전체(계정 포함)로 하고, 응답 파라미터 ARN이 요청 ARN과 정확히 같아야 한다. 없거나 다르면 속성 이름만 남기고 시작을 거절한다. 다른 계정의 같은 이름을 실행 계정 값으로 채우지 않는다.
- 엔드포인트는 코드에 고정하지 않는다. IPv6·듀얼스택은 SDK 표준 설정(예: `AWS_USE_DUALSTACK_ENDPOINT`)을 따른다.
- SDK `ssm`은 lambda 소스셋에만 들어간다(`lambdaImplementation`). ECS·bootJar에는 없다.
- 실제 AWS 호출 시험은 하지 않았다(NOT_RUN). 가짜 구현 시험(`SsmReferenceTest`)만 있다.

## DB 연결 TLS와 프로필 (RPL-637 후속)
- 프로필: `lambda`는 `dev`·`local`·`test`와 함께 활성화되면 시작을 거절한다(`ProtectedValueEnvironmentPostProcessor`, 비밀 읽기보다 먼저 확인).
- 최종 검사: 시작 때 만들어진 DataSource 빈마다 `LambdaDataSourceVerifier`가 연결 전에 한 번 더 본다. `spring.datasource.connection-fetch=lazy` 등으로 Boot이 DataSource를 프록시로 감싸도, 프록시가 감싼 HikariDataSource를 `isWrapperFor`·`unwrap`으로 찾아 그 Hikari를 검사한다. 빈 종류나 BPP 실행 순서에는 기대지 않는다. Hikari를 찾지 못하는 DataSource는 연결 전에 거절한다. 검사 내용: 실제 주소가 확정 주소와 정확히 같아야 하고, dataSourceClassName·JNDI가 비어야 하며, dataSourceProperties에 ssl*·socketFactory*·password·user·username·url이 없어야 한다. 어기면 시작을 멈춘다. 오류 문구에는 속성 이름만 남는다.
- 비밀 값에 `${`가 있으면 Spring이 다시 풀 수 있으므로 시작을 거절한다(속성 이름만 남긴다). DB 접속 주소에 `$`·`{`·`}`·`\`가 있어도 거절한다.
- 시작 때 확정하는 연결 값과 우회 차단 목록은 `ProtectedValueEnvironmentPostProcessor`가 소유한다. 아래 목록과 최종 검사에 없는 경로는 막히지 않는다(알려진 한계). 새 Hikari·pgjdbc 옵션이 생기면 목록과 최종 검사를 함께 고친다.
- Flyway·Liquibase: 별도 연결 설정은 모든 속성원과 비밀 참조 키에서 거절한다. `enabled`는 최종 값이 `false`여야 한다. `application.yml`이 원래 가진 Flyway 키(locations, baseline-on-migrate, validate-on-migrate)는 연결을 만들지 않으므로 허용한다(RPL-636).
- JPA: `spring.jpa.properties.*` 중 이름에 jdbc·connection·datasource가 있는 키는 거절한다. `application.yml`의 `hibernate.jdbc.time_zone`만 예외다(시각 변환 설정). 연결과 무관한 `hibernate.jdbc.batch_size` 같은 튜닝 키도 막히므로, 필요하면 근거와 함께 예외에 추가한다(RPL-636).
- `spring.datasource.url`은 시작 때 확정한다. `sslmode=verify-full`과 `sslrootcert=/var/task/rds-ca.pem`을 채우고, 값이 없으면 추가한다.
- 거절 대상: 더 약한 `sslmode`(disable·allow·prefer·require·verify-ca), 다른 `sslrootcert` 경로, `ssl`·`sslfactory`·`sslfactoryarg`·`sslhostnameverifier`·`socketFactory`(·`Arg`) 파라미터, 연결 주소를 바꾸는 `gssEncMode`·`service` 파라미터, 같은 TLS 파라미터의 중복, Hikari `credentials.*`·`credentials-provider-class-name`, `spring.datasource.connection-fetch`(프록시로 검사를 우회하므로 이름 자체를 거절), `jdbc:postgresql://`이 아닌 URL, URL 없음.
- CA 파일: Lambda zip 루트의 `rds-ca.pem`만이다. 원본은 `docker/rds-ap-northeast-2-bundle.pem`(SHA-256 `913fb5b814f17af79d4c1622584a8d0ceddf5b0d76fe353d0c7d1186cdd6b229`)이며 bootJar와 Lambda 이외의 산출물에는 `rds-ca.pem` 이름으로 넣지 않는다. ECS 이미지는 같은 번들을 `/etc/finance/rds-ca-bundle.pem`으로 둔다. 새로 내려받은 파일이 아니라 저장소에 있던 파일이다.
- 시험 DB(Testcontainers PostgreSQL)는 `ssl=on`으로 띄우고, 시험 실행마다 임시 폴더에 만든 시험 CA로 `verify-full` 연결한다(저장소에 키를 두지 않는다). 시험 CA 경로는 코드 전용 시험 주입점(`trustedCaPathForTests`)으로만 바뀌며 환경변수로는 바꿀 수 없다. PR CI의 Lambda 시험 step이 이 구성으로 통과한다(검증 run 51370728670, 2026-12-23). DB 연결 우회 이름(Hikari의 jdbc-url·password·username·driver, data-source-properties의 ssl*, 최상위 driver-class-name·type·jndi·xa)은 모든 속성원과 비밀 참조 키에서 거절한다.

## DB 풀 설정 우선순위
- `application-lambda.yml`의 `spring.datasource.hikari.*` 값(maximum-pool-size는 `FINANCE_DB_POOL_MAX_SIZE`, 기본 2, minimum-idle 0, idle-timeout 60000, max-lifetime 600000, connection-timeout 5000)은 기본값이다.
- 같은 속성의 `SPRING_DATASOURCE_HIKARI_*` 환경변수(예: `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE`)가 있으면 환경변수가 yml보다 우선한다. 배포 설정에서 풀을 바꿀 때는 이 우선순위를 기준으로 한다.

## 한계 (지금 상태에서 안 되는 것)
- Lambda 함수 URL, ALB 직접 연결, HTTP API(payload 2.0)는 지원하지 않는다. 핸들러는 REST API v1 이벤트만 받는다.
- 일반 DART 분석(`/finance/dart-earnings/analysis`)과 일반 분석(general-analysis) 경로는 `dev` 전용 또는 `local`/`test` 전용 빈이라 `lambda` 프로필에서는 등록되지 않는다. 해당 경로는 필터를 통과해도 컨트롤러가 없어 404가 된다. 기능을 옮기려면 별도 결정이 필요하다.
- 인메모리 일반 분석 저장소(`InMemoryGeneralAnalysisStore`)는 `local`/`test` 전용이라 Lambda에서 쓰이지 않는다. 실행 환경끼리 공유되지 않으므로 Lambda에 올리면 안 된다.
- 스케줄러, `@Async`, 백그라운드 작업, 파일 업로드 처리는 현재 코드에서 찾지 못했다(`src/main` 검색 기준).
- SnapStart는 끈 상태가 기본이다. 초기화 때 만든 컨텍스트에 신뢰 비밀값이 들어가므로, 스냅샷 보관 방식을 정하기 전에는 켜지 않는다.

## 신뢰 경계 (반드시 지킬 것)
`FinanceTrustedContextFilter`는 Gateway가 만든 `X-Finance-Subject` 등을 믿는다. 호출자가 이 헤더를 직접 보낼 수 있으면 다른 사용자의 저널을 읽을 수 있다.
- 안전한 구성: API Gateway(REST API)만 Lambda를 호출하고, 호출자의 `X-Finance-*` 헤더를 API Gateway가 덮어쓰거나 제거한 뒤 자신이 만든 값만 넘긴다. Lambda 호출 권한(리소스 기반 정책)은 그 API Gateway에만 준다.
- 위험한 구성: Lambda 함수 URL을 공개하거나, API Gateway가 클라이언트 헤더를 그대로 넘기는 구성. 이 경우 헤더를 위조할 수 있다.
- 코드로 우회를 만들지 않았다. 진입 구성 검증은 인프라 단계(Owner 승인 범위)에서 한다.
- 이벤트에 `multiValueHeaders`가 있어야 한다. 라이브러리는 이 값만 읽으므로 없으면 봉투 헤더를 읽지 못해 필터가 403(`untrusted_finance_context`)으로 거절한다(닫힌 상태).

## 실제 Lambda 실행까지 남은 조건
1. CI(`dev-release-pr-ci.yml`)에서 `lambdaTest`가 통과해야 한다. 로컬에는 Docker가 없어 이 시험은 NOT_RUN이다.
2. Spring Boot 4.1.0과 `aws-serverless-java-container-springboot4` 3.0.6(Spring Boot 4.0.8 기준 빌드) 호환은 `lambdaTest` 기동으로만 확인된다.
3. S3 경유 배포 경로(버킷, 함수 역할, 환경변수 `FINANCE_DB_*`, `APP_PROTECTED_VALUE_REFS`)를 인프라 Plan으로 준비한다. 비밀값은 Secrets Manager 등에서 주입하고 저장소에는 쓰지 않는다.
4. 진입 구성(API Gateway REST API, 헤더 덮어쓰기, 호출 권한)을 Plan으로 확정하고 Owner 승인을 받는다.
5. 실제 Lambda에서 기동 시간과 메모리를 측정한다(RPL-536 PoC 방식 참고). 측정 전에는 메모리·시간 값을 정하지 않는다.
6. ECS 배포와 Lambda 실행 둘 다 같은 Flyway 스키마를 본다. 스키마 변경 순서는 ECS 파이프라인 기준으로 한다.

## 하지 않은 것
- AWS 호출, 배포, 트래픽 전환을 하지 않았다.
- ECS 배포 워크플로(`dev-release.yml`)를 바꾸지 않았다. 따라서 배포 경로의 `test` 작업에는 `lambdaTest`가 없다. Lambda는 아직 배포하지 않으므로 이 상태가 안전하다. Lambda 배포를 시작하기 전에 배포 게이트에 넣어야 한다.
