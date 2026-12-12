package no.nordicbank.account.payment

import kotlinx.serialization.Serializable

const val PAYMENT_EVENTS_TOPIC = "payments.payment-events.v1"
const val PAYMENT_COMPLETED = "PaymentCompleted"

// Published once per payment. The ledger turns it into a debit and a credit.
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
