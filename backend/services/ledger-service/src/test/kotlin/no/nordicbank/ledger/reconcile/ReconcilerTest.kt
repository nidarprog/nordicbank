package no.nordicbank.ledger.reconcile

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import no.nordicbank.ledger.AccountBalance
import no.nordicbank.ledger.FakeReconciliations
import java.util.UUID

class ReconcilerTest :
    FunSpec({
        val karis = UUID.randomUUID()
        val olas = UUID.randomUUID()
        val onlyInLedger = UUID.randomUUID()

        fun ledger(vararg balances: Pair<UUID, Long>) =
            balances.map { (id, minor) -> AccountBalance(id, "NO03$id".take(15), "NOK", minor) }

        test("accounts that differ, or that only one side has, are found") {
            val bank = listOf(
                BankBalance(karis, "NO0300000000011", 100_00),
                BankBalance(olas, "NO0300000000033", 50_00),
            )
            val found = differences(bank, ledger(karis to 100_00, onlyInLedger to 5_00))

            found.map { it.accountId to (it.accountServiceMinor to it.ledgerMinor) }.toSet() shouldBe setOf(
                olas to (50_00L to null),
                onlyInLedger to (null to 5_00L),
            )
            differences(bank, ledger(karis to 100_00, olas to 50_00)).shouldBeEmpty()
        }

        test("a payment on its way is not a mismatch, the same difference twice in a row is") {
            var bank = listOf(BankBalance(karis, "NO0300000000011", 90_00))
            val repository = FakeReconciliations(ledger(karis to 100_00))
            val reconciler = Reconciler({ bank }, repository)

            reconciler.runOnce().mismatches.shouldBeEmpty()
            val second = reconciler.runOnce()
            second.mismatches.map { it.accountId } shouldBe listOf(karis)
            second.accounts shouldBe 1

            // The ledger caught up.
            repository.ledger = ledger(karis to 90_00)
            reconciler.runOnce().mismatches.shouldBeEmpty()

            // Traffic on the account: different numbers every run, so no alarm.
            bank = listOf(BankBalance(karis, "NO0300000000011", 80_00))
            reconciler.runOnce().mismatches.shouldBeEmpty()
            bank = listOf(BankBalance(karis, "NO0300000000011", 70_00))
            repository.ledger = ledger(karis to 80_00)
            reconciler.runOnce().mismatches.shouldBeEmpty()

            repository.runs.map { it.mismatches.size } shouldBe listOf(0, 1, 0, 0, 0)
        }

        test("the status shows counts only") {
            null.toStatus().status shouldBe "NOT_RUN"
        }
    })
