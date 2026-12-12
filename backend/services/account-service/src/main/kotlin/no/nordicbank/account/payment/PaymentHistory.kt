package no.nordicbank.account.payment

import kotlinx.serialization.Serializable
import no.nordicbank.account.MoneyDto
import java.math.BigDecimal
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** A payment as one of its two accounts sees it. */
data class HistoryEntry(
    val id: UUID,
    val incoming: Boolean,
    val counterpartIban: String,
    val amountMinor: Long,
    val currency: String,
    val message: String?,
    val createdAt: Instant,
)

/**
 * Where a page ended. The next page has the payments before this one. Time and id instead of a page number,
 * so a new payment coming in while the customer reads doesn't push the same line onto the next page.
 */
data class HistoryCursor(val createdAt: Instant, val id: UUID) {
    fun encode(): String = Base64.getUrlEncoder().withoutPadding().encodeToString("$createdAt|$id".toByteArray())

    companion object {
        fun decode(text: String): HistoryCursor? = runCatching {
            val parts = String(Base64.getUrlDecoder().decode(text)).split("|")
            HistoryCursor(Instant.parse(parts[0]), UUID.fromString(parts[1])).takeIf { parts.size == 2 }
        }.getOrNull()
    }
}

data class HistoryPage(val entries: List<HistoryEntry>, val next: HistoryCursor?)

interface PaymentHistoryRepository {
    /** Null when the account doesn't exist or belongs to someone else. */
    suspend fun history(ownerId: UUID, iban: String, before: HistoryCursor?, limit: Int): HistoryPage?
}

@Serializable
data class HistoryEntryDto(
    val id: String,
    val direction: String,
    val counterpartIban: String,
    val amount: MoneyDto,
    val message: String?,
    val createdAt: String,
)

@Serializable
data class HistoryPageDto(val payments: List<HistoryEntryDto>, val next: String?)

fun HistoryPage.toDto() = HistoryPageDto(
    payments = entries.map {
        HistoryEntryDto(
            id = it.id.toString(),
            direction = if (it.incoming) "IN" else "OUT",
            counterpartIban = it.counterpartIban,
            amount = MoneyDto(BigDecimal.valueOf(it.amountMinor, 2).toPlainString(), it.currency),
            message = it.message,
            createdAt = it.createdAt.toString(),
        )
    },
    next = next?.encode(),
)
