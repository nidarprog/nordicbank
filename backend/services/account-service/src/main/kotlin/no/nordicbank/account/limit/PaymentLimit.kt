package no.nordicbank.account.limit

import kotlinx.serialization.Serializable
import no.nordicbank.account.MoneyDto
import no.nordicbank.account.audit.Requester
import java.math.BigDecimal
import java.util.UUID

interface PaymentLimitRepository {
    /** The customer's own limit in øre, or null if they never set one. */
    suspend fun find(ownerId: UUID): Long?

    /** Saves the limit and its audit entry together. */
    suspend fun save(requester: Requester, limitMinor: Long)
}

/**
 * Payments above [limitMinor] need a recent login. The customer can set their own limit, but never above the
 * bank's, so a lower bank limit later also lowers every customer's.
 */
data class PaymentLimit(val limitMinor: Long, val bankLimitMinor: Long) {
    companion object {
        fun of(own: Long?, bankLimitMinor: Long) =
            PaymentLimit(minOf(own ?: bankLimitMinor, bankLimitMinor), bankLimitMinor)
    }
}

@Serializable
data class PaymentLimitDto(val limit: MoneyDto, val bankLimit: MoneyDto)

@Serializable
data class PaymentLimitRequestDto(val amount: String)

// Limits are in NOK for now, like every account in the bank.
private const val CURRENCY = "NOK"

fun minorToText(minor: Long): String = BigDecimal.valueOf(minor, 2).toPlainString()

fun PaymentLimit.toDto() = PaymentLimitDto(money(limitMinor), money(bankLimitMinor))

private fun money(minor: Long) = MoneyDto(BigDecimal.valueOf(minor, 2).toPlainString(), CURRENCY)

private val limitPattern = Regex("""^[0-9]{1,9}(\.[0-9]{1,2})?$""")

/** Like a payment amount, but 0 is allowed: then every payment needs a recent login. */
fun limitMinor(amount: String): Long? =
    if (limitPattern.matches(amount)) BigDecimal(amount).movePointRight(2).longValueExact() else null
