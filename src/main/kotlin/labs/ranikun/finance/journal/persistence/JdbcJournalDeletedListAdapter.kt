package labs.ranikun.finance.journal.persistence

import labs.ranikun.finance.common.persistence.ConditionalOnPostgresStore
import labs.ranikun.finance.identity.application.IdentityUserId
import labs.ranikun.finance.journal.application.JournalDeletedListPort
import labs.ranikun.finance.journal.application.JournalDeletedRecord
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.util.UUID

/** [JournalDeletedListPort]의 PostgreSQL 구현(기준 구현). */
@Repository
@ConditionalOnPostgresStore
class JdbcJournalDeletedListAdapter(private val jdbc: JdbcTemplate) : JournalDeletedListPort {

    // 건수는 Int라 문자열로 넣어도 안전하다. 바인딩하지 않아 포트로 옮기기 전과 같은 SQL 문이 실행된다.
    override fun findDeleted(owner: IdentityUserId, limitPlusOne: Int): List<JournalDeletedRecord> =
        jdbc.query(
            "SELECT id,type,revision,deleted_at FROM journals WHERE identity_user_id=? AND deleted_at IS NOT NULL " +
                "ORDER BY deleted_at DESC,id DESC LIMIT $limitPlusOne",
            { rs, _ ->
                JournalDeletedRecord(
                    journalId = rs.getObject("id", UUID::class.java),
                    type = rs.getString("type"),
                    revision = rs.getLong("revision"),
                    deletedAt = rs.getTimestamp("deleted_at").toInstant(),
                )
            },
            owner.value,
        )
}
