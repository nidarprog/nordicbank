package no.nordicbank.ledger.events

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import no.nordicbank.ledger.JournalEntry
import no.nordicbank.ledger.LedgerRepository
import java.util.UUID

fun paymentEvent(
    eventId: UUID = UUID.randomUUID(),
    amountMinor: Long = 25000,
    debitAccountId: String = "7b0f4c1e-1c2a-4d7e-9a51-0c6f1a2b3c01",
    creditAccountId: String = "7b0f4c1e-1c2a-4d7e-9a51-0c6f1a2b3c03",
    debitIban: String = "NO0300000000011",
    creditIban: String = "NO0300000000033",
    ownerId: String = "3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c01",
) = """
    {"eventId":"$eventId","paymentId":"${UUID.randomUUID()}","occurredAt":"2026-12-04T18:48:05.901428Z",
     "debitAccountId":"$debitAccountId","debitIban":"$debitIban",
     "debitOwnerId":"$ownerId",
     "creditAccountId":"$creditAccountId","creditIban":"$creditIban",
     "creditOwnerId":"3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c02",
     "amountMinor":$amountMinor,"currency":"NOK","futureField":"ignored"}
""".trimIndent()

class PaymentEventHandlerTest :
    FunSpec({
        test("payment becomes one entry: money out of the debit account, into the credit account") {
            val ledger = mockk<LedgerRepository>()
            val entry = slot<JournalEntry>()
            every { ledger.record(capture(entry)) } returns true
            val eventId = UUID.randomUUID()

            PaymentEventHandler(ledger).handle("PaymentCompleted", paymentEvent(eventId)) shouldBe Outcome.Booked

            entry.captured.eventId shouldBe eventId
            entry.captured.postings.map { it.account.iban to it.amountMinor } shouldBe listOf(
                "NO0300000000011" to -25000L,
                "NO0300000000033" to 25000L,
            )
        }

        test("an event booked before is reported as duplicate") {
            val ledger = mockk<LedgerRepository>()
            every { ledger.record(any()) } returns false
            PaymentEventHandler(ledger).handle("PaymentCompleted", paymentEvent()) shouldBe Outcome.Duplicate
        }

        test("other event types are skipped and broken events rejected, without touching the ledger") {
            val ledger = mockk<LedgerRepository>()
            val handler = PaymentEventHandler(ledger)

            handler.handle("AccountOpened", paymentEvent()).shouldBeInstanceOf<Outcome.Skipped>()
            handler.handle(null, paymentEvent()).shouldBeInstanceOf<Outcome.Skipped>()
            handler.handle("PaymentCompleted", "not json").shouldBeInstanceOf<Outcome.Rejected>()
            handler.handle("PaymentCompleted", paymentEvent(amountMinor = -100)).shouldBeInstanceOf<Outcome.Rejected>()
            handler.handle("PaymentCompleted", paymentEvent(amountMinor = 0)).shouldBeInstanceOf<Outcome.Rejected>()
            val sameAccount = paymentEvent(creditAccountId = "7b0f4c1e-1c2a-4d7e-9a51-0c6f1a2b3c01")
            handler.handle("PaymentCompleted", sameAccount).shouldBeInstanceOf<Outcome.Rejected>()

            verify(exactly = 0) { ledger.record(any()) }
        }

        test("database errors are not swallowed, so the consumer retries") {
            val ledger = mockk<LedgerRepository>()
            every { ledger.record(any()) } throws IllegalStateException("database down")
            shouldThrow<IllegalStateException> {
                PaymentEventHandler(ledger).handle("PaymentCompleted", paymentEvent())
            }
        }
    })
