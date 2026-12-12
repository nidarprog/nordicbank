package no.nordicbank.ledger

import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

// A customer account as the ledger knows it. Created the first time an event mentions it.
data class CustomerAccount(val id: UUID, val iban: String, val ownerId: UUID, val currency: String)

// One side of an entry. Positive is money into the account, negative is money out.
data class Posting(val account: CustomerAccount, val amountMinor: Long)

data class JournalEntry(
    val eventId: UUID,
    val description: String,
    val occurredAt: Instant,
    val postings: List<Posting>,
) {
    init {
        require(postings.size >= 2) { "an entry needs at least two postings" }
        require(postings.groupBy { it.account.currency }.all { (_, p) -> p.sumOf { it.amountMinor } == 0L }) {
            "postings must sum to zero"
        }
    }
}

data class AccountBalance(val accountId: UUID, val iban: String, val currency: String, val balanceMinor: Long)

interface LedgerRepository {
    // Returns false when the event was booked before. Blocking, called from the Kafka consumer thread.
    fun record(entry: JournalEntry): Boolean

    suspend fun balances(ownerId: UUID): List<AccountBalance>

    suspend fun isHealthy(): Boolean
}

@Serializable
data class MoneyDto(val amount: String, val currency: String)

@Serializable
data class LedgerAccountDto(val accountId: String, val iban: String, val balance: MoneyDto)

fun AccountBalance.toDto() = LedgerAccountDto(
    accountId = accountId.toString(),
    iban = iban,
    balance = MoneyDto(BigDecimal.valueOf(balanceMinor, 2).toPlainString(), currency),
)
