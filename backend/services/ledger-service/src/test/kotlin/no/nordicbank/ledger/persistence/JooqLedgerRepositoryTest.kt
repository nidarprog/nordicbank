package no.nordicbank.ledger.persistence

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import no.nordicbank.ledger.AccountBalance
import no.nordicbank.ledger.CustomerAccount
import no.nordicbank.ledger.JournalEntry
import no.nordicbank.ledger.Posting
import java.sql.SQLException
import java.time.Instant
import java.util.UUID

/** Double-entry rules, checked against a real PostgreSQL. Skipped when Docker is not available. */
class JooqLedgerRepositoryTest :
    FunSpec({
        val kari = UUID.fromString("3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c01")

        fun account(owner: UUID = UUID.randomUUID()) =
            CustomerAccount(UUID.randomUUID(), "NO98" + (10_000_000_000L..99_999_999_999L).random(), owner, "NOK")

        fun transfer(from: CustomerAccount, to: CustomerAccount, amount: Long, eventId: UUID = UUID.randomUUID()) =
            JournalEntry(eventId, "Test", Instant.now(), listOf(Posting(from, -amount), Posting(to, amount)))

        test("demo opening balances match account-service's demo accounts").config(enabledIf = { dockerAvailable }) {
            val balances = JooqLedgerRepository(TestDatabase.dataSource).balances(kari)
            balances.map { it.iban to it.balanceMinor } shouldBe listOf(
                "NO0300000000011" to 2450075L,
                "NO0300000000022" to 15000000L,
            )
        }

        test("a payment moves the amount and creates unknown accounts").config(enabledIf = { dockerAvailable }) {
            val repository = JooqLedgerRepository(TestDatabase.dataSource)
            val owner = UUID.randomUUID()
            val from = account(owner)
            val to = account(owner)

            repository.record(transfer(from, to, 30_00)) shouldBe true
            repository.record(transfer(to, from, 10_00)) shouldBe true

            repository.balances(owner).associate { it.iban to it.balanceMinor } shouldBe
                mapOf(from.iban to -20_00L, to.iban to 20_00L)
        }

        test("the same event is booked once").config(enabledIf = { dockerAvailable }) {
            val repository = JooqLedgerRepository(TestDatabase.dataSource)
            val owner = UUID.randomUUID()
            val from = account(owner)
            val to = account(owner)
            val entry = transfer(from, to, 5_00)

            repository.record(entry) shouldBe true
            repository.record(entry.copy(description = "Redelivered")) shouldBe false

            repository.balances(owner).first { it.iban == to.iban } shouldBe AccountBalance(to.id, to.iban, "NOK", 5_00)
        }

        test("the database refuses an entry that doesn't balance").config(enabledIf = { dockerAvailable }) {
            val entry = UUID.randomUUID()
            val error = shouldThrow<SQLException> {
                TestDatabase.dataSource.connection.use { connection ->
                    connection.autoCommit = false
                    connection.createStatement().use {
                        it.execute(
                            "insert into journal_entry (id, event_id, description, occurred_at) " +
                                "values ('$entry', '$entry', 'Broken', now())",
                        )
                        it.execute(
                            "insert into posting (entry_id, account_id, amount_minor, currency) values " +
                                "('$entry', '7b0f4c1e-1c2a-4d7e-9a51-0c6f1a2b3c01', 100, 'NOK'), " +
                                "('$entry', '00000000-0000-0000-0000-0000000000a1', -99, 'NOK')",
                        )
                    }
                    connection.commit()
                }
            }
            error.message shouldContain "does not balance"
        }

        test("history can't be changed or deleted").config(enabledIf = { dockerAvailable }) {
            listOf(
                "update posting set amount_minor = amount_minor + 1",
                "delete from posting",
                "update journal_entry set description = 'changed'",
                "delete from journal_entry",
                "truncate posting cascade",
            ).forEach { sql ->
                shouldThrow<SQLException> { TestDatabase.execute(sql) }.message shouldContain "append-only"
            }
        }

        test("all postings in the ledger sum to zero").config(enabledIf = { dockerAvailable }) {
            TestDatabase.long("select coalesce(sum(amount_minor), 0) from posting") shouldBe 0
        }
    })
