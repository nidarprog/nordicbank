package no.nordicbank.account.payment

import kotlinx.serialization.Serializable
import no.nordicbank.account.MoneyDto
import no.nordicbank.account.audit.Requester
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

const val UNKNOWN_CLIENT = "unknown"

// Transfer between two accounts in the bank. Payments to other banks come later.
data class PaymentCommand(
    val ownerId: UUID,
    val idempotencyKey: String,
    val fromIban: String,
    val toIban: String,
    val amountMinor: Long,
    val currency: String,
    val message: String?,
    // Where the request came from, for the audit log. Not part of the request itself.
    val clientId: String = UNKNOWN_CLIENT,
    val requestId: String? = null,
) {
    val requester get() = Requester(ownerId, clientId, requestId)

    // Same key with a different request must be refused, so we keep a hash of what was asked for.
    fun requestHash(): String {
        val text = listOf(fromIban, toIban, amountMinor.toString(), currency, message.orEmpty()).joinToString("\n")
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

data class Payment(
    val id: UUID,
    val fromIban: String,
    val toIban: String,
    val amountMinor: Long,
    val currency: String,
    val message: String?,
    val createdAt: Instant,
)

sealed interface PaymentResult {
    data class Created(val payment: Payment) : PaymentResult

    // Same Idempotency-Key and same request as before: the first result is returned, nothing is paid twice.
    data class Replayed(val payment: Payment) : PaymentResult

    sealed class Rejected(val error: String) : PaymentResult

    // Also used when the account exists but belongs to someone else, so we don't reveal which accounts exist.
    data object AccountNotFound : Rejected("account_not_found")

    data object UnknownCreditor : Rejected("unknown_creditor_account")

    data object SameAccount : Rejected("same_account")

    data object CurrencyMismatch : Rejected("currency_mismatch")

    data object InsufficientFunds : Rejected("insufficient_funds")

    data object IdempotencyKeyReused : Rejected("idempotency_key_reused")
}

interface PaymentRepository {
    suspend fun pay(command: PaymentCommand): PaymentResult
}

@Serializable
data class PaymentRequestDto(
    val fromIban: String,
    val toIban: String,
    val amount: String,
    val currency: String,
    val message: String? = null,
)

@Serializable
data class PaymentDto(
    val id: String,
    val status: String,
    val fromIban: String,
    val toIban: String,
    val amount: MoneyDto,
    val message: String?,
    val createdAt: String,
)

fun Payment.toDto() = PaymentDto(
    id = id.toString(),
    status = "COMPLETED",
    fromIban = fromIban,
    toIban = toIban,
    amount = MoneyDto(BigDecimal.valueOf(amountMinor, 2).toPlainString(), currency),
    message = message,
    createdAt = createdAt.toString(),
)

private val ibanPattern = Regex("^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$")
private val amountPattern = Regex("^[0-9]{1,9}(\\.[0-9]{1,2})?$")
private val currencyPattern = Regex("^[A-Z]{3}$")
private const val MAX_MESSAGE_LENGTH = 140

// Returns null when the request is not valid. Amounts are decimal strings like "250.00", never floats.
fun PaymentRequestDto.toCommand(ownerId: UUID, idempotencyKey: String): PaymentCommand? {
    val minor = amountMinor(amount)
    val valid = isIban(fromIban) &&
        isIban(toIban) &&
        currencyPattern.matches(currency) &&
        (message == null || message.length <= MAX_MESSAGE_LENGTH) &&
        message?.any { it.isISOControl() } != true
    if (minor == null || !valid) return null
    return PaymentCommand(ownerId, idempotencyKey, fromIban, toIban, minor, currency, message)
}

fun isIban(text: String) = ibanPattern.matches(text)

fun amountMinor(amount: String): Long? {
    if (!amountPattern.matches(amount)) return null
    val minor = BigDecimal(amount).movePointRight(2).longValueExact()
    return minor.takeIf { it > 0 }
}
