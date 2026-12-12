package no.nordicbank.ledger.events

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import no.nordicbank.ledger.CustomerAccount
import no.nordicbank.ledger.JournalEntry
import no.nordicbank.ledger.LedgerRepository
import no.nordicbank.ledger.Posting
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.UUID

const val PAYMENT_EVENTS_TOPIC = "payments.payment-events.v1"
const val PAYMENT_COMPLETED = "PaymentCompleted"

private val log = LoggerFactory.getLogger(PaymentEventHandler::class.java)
private val currencyPattern = Regex("^[A-Z]{3}$")

// The ledger's own copy of the event contract. Services don't share code for this, only the JSON.
@Serializable
data class PaymentCompletedEvent(
    val eventId: String,
    val paymentId: String,
    val occurredAt: String,
    val debitAccountId: String,
    val debitIban: String,
    val debitOwnerId: String,
    val creditAccountId: String,
    val creditIban: String,
    val creditOwnerId: String,
    val amountMinor: Long,
    val currency: String,
)

sealed interface Outcome {
    data object Booked : Outcome

    data object Duplicate : Outcome

    data class Skipped(val reason: String) : Outcome

    // Can't be booked, now or later. The consumer puts it on the dead letter topic.
    data class Rejected(val reason: String) : Outcome
}

class PaymentEventHandler(private val ledger: LedgerRepository) {
    private val json = Json { ignoreUnknownKeys = true }

    // Database errors are thrown so the consumer can decide whether to try again. A broken event is
    // rejected, since retrying it would block every event behind it. Other event types are skipped: they
    // are for someone else, or newer than this code.
    fun handle(eventType: String?, payload: String): Outcome {
        if (eventType != PAYMENT_COMPLETED) return Outcome.Skipped("not a payment event: $eventType")
        val parsed = runCatching { json.decodeFromString<PaymentCompletedEvent>(payload).toEntry() }
        val entry = parsed.getOrNull()
        return when {
            entry == null -> {
                log.error("Could not book payment event: {}", parsed.exceptionOrNull()?.message)
                Outcome.Rejected("invalid event: ${parsed.exceptionOrNull()?.message}")
            }
            ledger.record(entry) -> Outcome.Booked
            else -> Outcome.Duplicate
        }
    }

    private fun PaymentCompletedEvent.toEntry(): JournalEntry {
        require(amountMinor > 0) { "amount must be positive" }
        require(currencyPattern.matches(currency)) { "bad currency" }
        val debit = CustomerAccount(UUID.fromString(debitAccountId), debitIban, UUID.fromString(debitOwnerId), currency)
        val credit =
            CustomerAccount(UUID.fromString(creditAccountId), creditIban, UUID.fromString(creditOwnerId), currency)
        require(debit.id != credit.id) { "debit and credit are the same account" }
        return JournalEntry(
            eventId = UUID.fromString(eventId),
            description = "Payment $paymentId",
            occurredAt = Instant.parse(occurredAt),
            postings = listOf(Posting(debit, -amountMinor), Posting(credit, amountMinor)),
        )
    }
}
