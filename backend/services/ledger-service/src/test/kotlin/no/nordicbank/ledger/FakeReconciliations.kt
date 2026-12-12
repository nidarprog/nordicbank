package no.nordicbank.ledger

import no.nordicbank.ledger.reconcile.ReconciliationRepository
import no.nordicbank.ledger.reconcile.ReconciliationRun

class FakeReconciliations(var ledger: List<AccountBalance> = emptyList()) : ReconciliationRepository {
    val runs = mutableListOf<ReconciliationRun>()

    override suspend fun customerBalances() = ledger

    override suspend fun save(run: ReconciliationRun) {
        runs += run
    }

    override suspend fun latest() = runs.lastOrNull()
}
