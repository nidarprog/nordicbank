package no.nordicbank.ledger.persistence

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import no.nordicbank.ledger.reconcile.Mismatch
import no.nordicbank.ledger.reconcile.ReconciliationRun
import java.time.Instant
import java.util.UUID

class JooqReconciliationRepositoryTest :
    FunSpec({
        test("customer balances come from the postings, and runs are saved").config(enabledIf = { dockerAvailable }) {
            val repository = JooqReconciliationRepository(TestDatabase.dataSource)

            // The demo accounts from the opening entry. The internal account is not a customer's.
            val balances = repository.customerBalances().associateBy { it.iban }
            balances.getValue("NO0300000000022").balanceMinor shouldBe 150_000_00
            balances.values.none { it.iban.isEmpty() } shouldBe true

            val at = Instant.parse("2026-12-05T22:00:00.123456Z")
            val mismatch = Mismatch(UUID.randomUUID(), "NO0300000000099", null, 12_00)
            repository.save(ReconciliationRun(at.minusSeconds(60), 3, emptyList()))
            repository.save(ReconciliationRun(at, 4, listOf(mismatch)))

            val latest = repository.latest().shouldNotBeNull()
            latest shouldBe ReconciliationRun(at, 4, listOf(mismatch))
        }
    })
