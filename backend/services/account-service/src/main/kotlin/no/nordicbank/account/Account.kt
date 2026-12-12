package no.nordicbank.account

import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.util.UUID

data class Account(
    val id: UUID,
    val iban: String,
    val name: String,
    val currency: String,
    /** Balance in minor units (øre), to avoid floating point arithmetic on money. */
    val balanceMinor: Long,
)

interface AccountRepository {
    suspend fun findByOwner(ownerId: UUID): List<Account>

    /** Every account in the bank. Only for the ledger's reconciliation. */
    suspend fun all(): List<Account>

    suspend fun isHealthy(): Boolean
}

@Serializable
data class MoneyDto(val amount: String, val currency: String)

@Serializable
data class AccountDto(val id: String, val iban: String, val name: String, val balance: MoneyDto)

/** What the ledger needs to check an account: which one, and its balance. Nothing about the owner. */
@Serializable
data class BalanceDto(val accountId: String, val iban: String, val balance: MoneyDto)

fun Account.toBalanceDto() = BalanceDto(
    accountId = id.toString(),
    iban = iban,
    balance = MoneyDto(BigDecimal.valueOf(balanceMinor, 2).toPlainString(), currency),
)

fun Account.toDto() = AccountDto(
    id = id.toString(),
    iban = iban,
    name = name,
    balance = MoneyDto(BigDecimal.valueOf(balanceMinor, 2).toPlainString(), currency),
)
