package no.nordicbank.ledger.events

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.sql.SQLException

class FailuresTest :
    FunSpec({
        test("bad data, broken constraints and the ledger's own rules are refused for good") {
            refusedForGood(RuntimeException(SQLException("value too long", "22001"))) shouldBe "22001"
            refusedForGood(IllegalStateException(RuntimeException(SQLException("dup", "23505")))) shouldBe "23505"
            refusedForGood(SQLException("journal entry does not balance", "P0001")) shouldBe "P0001"
        }

        test("a lost connection, a deadlock or no SQL error at all may work next time") {
            refusedForGood(RuntimeException(SQLException("connection refused", "08001"))).shouldBeNull()
            refusedForGood(RuntimeException(SQLException("deadlock detected", "40P01"))).shouldBeNull()
            refusedForGood(SQLException("no state")).shouldBeNull()
            refusedForGood(IllegalStateException("pool timed out")).shouldBeNull()
        }
    })
