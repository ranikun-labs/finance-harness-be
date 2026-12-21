package labs.ranikun.finance.journal.application

import labs.ranikun.finance.identity.application.IdentityUserId
import java.util.UUID

/**
 * Journal 조회 전용 포트. 조회 서비스는 저장소 기술(JPA/JDBC, 향후 DynamoDB)을 모르고 이 포트만 안다.
 * 모든 메서드는 소유자(owner)를 인자로 받아 사용자 단위 격리를 포트 계약으로 강제한다.
 * 삭제된(soft-delete) Journal은 어떤 메서드로도 보이지 않는다.
 * 구현체 계약은 JournalReadStoreContractTests가 검증한다.
 */
interface JournalReadStore {

    fun findDetail(owner: IdentityUserId, journalId: UUID): JournalDetailRecord?

    fun findStudyOpenQuestions(owner: IdentityUserId, journalId: UUID): List<String>

    fun findList(owner: IdentityUserId, cursor: JournalCursor?, limitPlusOne: Int, type: String? = null): List<JournalListRecord>
}
