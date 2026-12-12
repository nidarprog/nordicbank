package no.nordicbank.portal.events

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import no.nordicbank.portal.bank.Money
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.util.Currency

const val PAYMENT_EVENTS_TOPIC = "payments.payment-events.v1"
const val PAYMENT_COMPLETED = "PaymentCompleted"

private val log = LoggerFactory.getLogger(IncomingPayments::class.java)

// The fields of account-service's event the portal needs. The rest is ignored.
@Serializable
private data class PaymentCompletedEvent(
    val occurredAt: String,
    val debitIban: String,
    val debitOwnerId: String,
    val creditIban: String,
    val creditOwnerId: String,
    val amountMinor: Long,
    val currency: String,
)

/** Money that came in to one of the customer's accounts, as the page gets it. */
@Serializable
data class Incoming(val fromIban: String, val toIban: String, val amount: Money, val at: String)

private class Addressed(val ownerId: String, val incoming: Incoming)

/**
 * Hands payment events on to the customers who have the portal open. Nothing is kept: a customer who is not
 * connected when the money comes in sees it in the history instead. A slow page loses the oldest events
 * rather than holding up the others.
 */
class IncomingPayments {
    private val json = Json { ignoreUnknownKeys = true }
    private val events = MutableSharedFlow<Addressed>(
        extraBufferCapacity = BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    fun publish(eventType: String?, payload: String) {
        val event = if (eventType == PAYMENT_COMPLETED) read(payload) else null
        // Moving money between your own accounts is not news.
        if (event == null || event.debitOwnerId == event.creditOwnerId) return
        val amount = Money(toAmount(event.amountMinor, event.currency), event.currency)
        val incoming = Incoming(event.debitIban, event.creditIban, amount, event.occurredAt)
        events.tryEmit(Addressed(event.creditOwnerId, incoming))
    }

    private fun read(payload: String): PaymentCompletedEvent? =
        runCatching { json.decodeFromString<PaymentCompletedEvent>(payload) }
            .onFailure { log.warn("Could not read payment event: {}", it.message) }
            .getOrNull()

    /** [onOpen] runs once the subscription is in place, so nothing published after it is missed. */
    fun forOwner(ownerId: String, onOpen: suspend () -> Unit): Flow<Incoming> =
        events.onSubscription { onOpen() }.filter { it.ownerId == ownerId }.map { it.incoming }

    private fun toAmount(minor: Long, currency: String): String {
        val digits = runCatching { Currency.getInstance(currency).defaultFractionDigits }.getOrDefault(2)
        return BigDecimal.valueOf(minor, digits.coerceAtLeast(0)).toPlainString()
    }

    private companion object {
        const val BUFFER = 256
    }
}
