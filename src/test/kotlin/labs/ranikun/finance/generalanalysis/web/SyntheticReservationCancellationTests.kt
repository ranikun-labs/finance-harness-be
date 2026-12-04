package labs.ranikun.finance.generalanalysis.web

import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** Test-only composition; not a Finance API, Platform contract, or persistent CAS. */
class SyntheticReservationCancellationTests {
    private enum class State { RESERVED, RUNNING, CANCELLED, COMPLETED, EXPIRED }
    private data class Record(val owner: String, val expiry: Long, var state: State, var output: String? = null, var stage: Int = 0)
    private class Harness {
        private val rows = mutableMapOf<UUID, Record>()
        var clock = 0L
        var transport = 0; private set
        var platformReceipts = 0; private set
        var modelAdmissions = 0; private set
        var successWrites = 0; private set
        var terminalWrites = 0; private set
        @Synchronized fun reserve(owner: String): UUID = UUID.randomUUID().also { rows[it] = Record(owner, clock + 10, State.RESERVED) }
        @Synchronized private fun owned(owner: String, id: UUID): Record? = rows[id]?.takeIf { it.owner == owner }
        @Synchronized fun status(owner: String, id: UUID): String? {
            val row = owned(owner, id) ?: return null
            expire(row)
            return row.state.name
        }
        @Synchronized fun execute(owner: String, id: UUID): Boolean {
            val row = owned(owner, id) ?: return false
            expire(row)
            if (row.state != State.RESERVED) return false
            row.state = State.RUNNING
            return true
        }
        @Synchronized fun cancel(owner: String, id: UUID): String? {
            val row = owned(owner, id) ?: return null
            expire(row)
            if (row.state == State.RESERVED || row.state == State.RUNNING) {
                row.state = State.CANCELLED; row.output = null; terminalWrites++
            }
            return row.state.name
        }
        @Synchronized fun financeFence(owner: String, id: UUID): Boolean {
            val row = owned(owner, id) ?: return false
            if (row.state != State.RUNNING || row.stage != 0) return false
            row.stage = 1
            transport++; platformReceipts++
            return true
        }
        @Synchronized fun platformFence(owner: String, id: UUID): Boolean {
            val row = owned(owner, id) ?: return false
            if (row.state != State.RUNNING || row.stage != 1) return false
            row.stage = 2
            modelAdmissions++
            return true
        }
        @Synchronized fun complete(owner: String, id: UUID, output: String): Boolean {
            val row = owned(owner, id) ?: return false
            if (row.state != State.RUNNING || row.stage != 2) return false
            row.state = State.COMPLETED; row.output = output; successWrites++; terminalWrites++
            return true
        }
        @Synchronized fun raw(owner: String, id: UUID): Pair<String, String?>? = owned(owner, id)?.let { it.state.name to it.output }
        private fun expire(row: Record) {
            if (row.state == State.RESERVED && clock >= row.expiry) { row.state = State.EXPIRED; terminalWrites++ }
        }
    }

    @Test fun reservationExpiryOwnerAndExecuteRetry() {
        val h = Harness(); val id = h.reserve("owner-a")
        assertThat(h.status("owner-b", id)).isNull()
        assertThat(h.cancel("owner-b", id)).isNull()
        assertThat(h.execute("owner-b", id)).isFalse()
        assertThat(h.status("owner-a", id)).isEqualTo("RESERVED")
        h.clock = 10
        assertThat(h.execute("owner-a", id)).isFalse()
        assertThat(h.status("owner-a", id)).isEqualTo("EXPIRED")
        assertThat(h.terminalWrites).isEqualTo(1)
        val next = h.reserve("owner-a")
        assertThat(next).isNotEqualTo(id)
        assertThat(h.execute("owner-a", next)).isTrue()
        assertThat(h.execute("owner-a", next)).isFalse()
    }

    @Test fun cancelBeforeFinanceTransportPreventsReceipt() {
        val h = Harness(); val id = h.reserve("owner-a")
        assertThat(h.execute("owner-a", id)).isTrue()
        assertThat(h.cancel("owner-a", id)).isEqualTo("CANCELLED")
        assertThat(h.cancel("owner-a", id)).isEqualTo("CANCELLED")
        assertThat(h.financeFence("owner-a", id)).isFalse()
        assertThat(h.transport).isZero(); assertThat(h.platformReceipts).isZero(); assertThat(h.modelAdmissions).isZero()
        assertThat(h.raw("owner-a", id)).isEqualTo("CANCELLED" to null)
        assertThat(h.terminalWrites).isEqualTo(1); assertThat(h.successWrites).isZero()
    }

    @Test fun cancelAfterPlatformReceiptPreventsProviderAdmission() {
        val h = Harness(); val id = h.reserve("owner-a")
        assertThat(h.execute("owner-a", id)).isTrue()
        assertThat(h.financeFence("owner-a", id)).isTrue()
        assertThat(h.financeFence("owner-a", id)).isFalse()
        assertThat(h.cancel("owner-a", id)).isEqualTo("CANCELLED")
        assertThat(h.platformFence("owner-a", id)).isFalse()
        assertThat(h.transport).isEqualTo(1); assertThat(h.platformReceipts).isEqualTo(1); assertThat(h.modelAdmissions).isZero()
        assertThat(h.raw("owner-a", id)).isEqualTo("CANCELLED" to null)
        assertThat(h.terminalWrites).isEqualTo(1); assertThat(h.successWrites).isZero()
    }

    @Test fun lateSuccessLosesAndCompletionFirstRemainsFinal() {
        val h = Harness(); val first = h.reserve("owner-a")
        assertThat(h.execute("owner-a", first)).isTrue(); assertThat(h.financeFence("owner-a", first)).isTrue()
        assertThat(h.platformFence("owner-a", first)).isTrue()
        assertThat(h.platformFence("owner-a", first)).isFalse()
        assertThat(h.cancel("owner-a", first)).isEqualTo("CANCELLED")
        assertThat(h.complete("owner-a", first, "synthetic-late")).isFalse()
        assertThat(h.raw("owner-a", first)).isEqualTo("CANCELLED" to null)
        assertThat(h.successWrites).isZero(); assertThat(h.terminalWrites).isEqualTo(1)
        val second = h.reserve("owner-a")
        assertThat(h.execute("owner-a", second)).isTrue(); assertThat(h.financeFence("owner-a", second)).isTrue()
        assertThat(h.platformFence("owner-a", second)).isTrue()
        assertThat(h.complete("owner-a", second, "synthetic-success")).isTrue()
        assertThat(h.cancel("owner-a", second)).isEqualTo("COMPLETED")
        assertThat(h.cancel("owner-a", second)).isEqualTo("COMPLETED")
        assertThat(h.raw("owner-a", second)).isEqualTo("COMPLETED" to "synthetic-success")
        assertThat(h.modelAdmissions).isEqualTo(2); assertThat(h.successWrites).isEqualTo(1); assertThat(h.terminalWrites).isEqualTo(2)
    }
}
