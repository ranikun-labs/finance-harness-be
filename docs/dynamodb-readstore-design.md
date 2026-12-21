# Journal 조회 포트 DynamoDB 설계 메모 (RPL-566, 설계만)

상태: 초안. 코드·테이블은 만들지 않는다. 기준 구현은 JPA/JDBC이고 DynamoDB 어댑터는 `JournalReadStoreContractTests`를 같은 서브클래스 방식으로 통과해야 한다(ADR-0026).

## 포트와 목적
`JournalReadStore`(application)는 상세·열린 질문·목록 3개 읽기만 제공한다. 모든 메서드가 `owner`를 인자로 받는다. 금액·수량·통화는 현재 저장·조회하지 않으므로 이 메모에도 없다. 추가될 때는 문자열 10진수로 저장하고 KRW 고정은 하지 않는다.

## 키 설계(후보)
| 항목 | PK | SK | 비고 |
|---|---|---|---|
| Journal 본문(투자/학습 공통 항목) | `USER#<identityUserId>` | `J#<journalId>` | type, 시각, revision, 상세 필드, 열린 질문(리스트 속성, 순서 보존) |
| 목록 정렬 | 같은 PK | LSI `lsi_occurred`: `OCC#<occurredAtUtc ISO, 고정폭>#<journalId>` | occurredAt DESC, id DESC = 역순 조회(ScanIndexForward=false) |
| 종류 필터 | 같은 PK | LSI `lsi_type_occurred`: `<type>#<occurredAtUtc>#<journalId>` | type 필터 + 커서 |
| 삭제 | 같은 항목의 `deletedAt` | | 삭제된 항목은 LSI 키 속성을 제거(sparse)해 목록에서 자동 제외. 상세는 `deletedAt` 존재 시 없음 처리 |

LSI는 테이블 생성 시에만 정의할 수 있다. 후속 쓰기 포트(OCC, 멱등성)가 같은 테이블을 쓰므로 테이블 생성 전에 LSI 목록을 확정해야 한다. 이 PR은 확정이 아니라 조회 요구를 제시한다.

## 조회 패턴 대응
- 상세: GetItem(PK, SK). 열린 질문은 본문 항목의 리스트로 같이 읽는다(관계형의 2번째 쿼리 불필요, 단 포트는 둘 다 유지).
- 목록: Query(PK, LSI, ScanIndexForward=false, Limit=limitPlusOne). 커서는 마지막 항목의 `(occurredAtUtc, journalId)`를 ExclusiveStartKey로 변환한다. 정렬키에 id가 포함되어 동일 시각 타이브레이크가 결정적이다.
- 시각 정밀도: SQL timestamptz와 같은 마이크로초 이하 손실 여부를 Parity 시험에서 고정한다.

## 격리
사용자 격리는 PK 접두사로 구조적으로 강제된다. 어댑터 코드는 `owner`로만 키를 만들며 사용자 입력 PK를 받지 않는다. Scan 금지. IAM 조건(`dynamodb:LeadingKeys`)은 후속 보강 후보다.

## 후속 포트와의 관계(Finance Main 담당)
- Retrospective: 같은 PK, SK `J#<id>#R#<createdAt>#<retroId>`.
- Command(수정·삭제): 본문 항목 조건부 갱신(`revision = :expected`)과 TransactWrite. 읽기 포트는 변경하지 않는다.
- Create+멱등성: SK `IDEM#<operation>#<key>` 항목과 본문을 TransactWrite로 원자 기록(포트는 PR #60에서 분리됨).
- 읽기는 기본 최종 일관성이나 쓰기 직후 상세 조회가 필요하면 ConsistentRead=true를 상세에 쓴다(목록은 LSI라 강한 일관성 가능).

## 미결(Owner·Finance Main 결정 필요)
1. LSI 2개를 테이블 생성 시 확정할지(되돌리려면 테이블 재생성).
2. 시각 문자열 형식(고정폭 UTC, 소수 자릿수).
3. 항목 크기 한도(400KB) 대비 reasoning/keyContent/질문 최대 길이는 현재 검증 규칙 안에서 안전한지 확인.
