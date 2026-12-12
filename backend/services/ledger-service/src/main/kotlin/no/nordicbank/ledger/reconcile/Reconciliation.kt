package no.nordicbank.ledger.reconcile

import kotlinx.serialization.Serializable
import no.nordicbank.ledger.AccountBalance
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.UUID

private val log = LoggerFactory.getLogger(Reconciler::class.java)

/** An account's balance as account-service has it. */
data class BankBalance(val accountId: UUID, val iban: String, val balanceMinor: Long)

/** A null side means that service doesn't know the account at all. */
data class Mismatch(val accountId: UUID, val iban: String, val accountServiceMinor: Long?, val ledgerMinor: Long?)

data class ReconciliationRun(val checkedAt: Instant, val accounts: Int, val mismatches: List<Mismatch>)

fun interface BalanceSource {
    suspend fun balances(): List<BankBalance>
}

interface ReconciliationRepository {
    /** The balance of every customer account, summed from the postings. */
    suspend fun customerBalances(): List<AccountBalance>

    suspend fun save(run: ReconciliationRun)

    suspend fun latest(): ReconciliationRun?
}

/** Every account where the two sides don't agree, or that only one side knows. */
fun differences(bank: List<BankBalance>, ledger: List<AccountBalance>): List<Mismatch> {
    val bankById = bank.associateBy { it.accountId }
    val ledgerById = ledger.associateBy { it.accountId }
    return (bankById.keys + ledgerById.keys).mapNotNull { id ->
        val inBank = bankById[id]
        val inLedger = ledgerById[id]
        val iban = inBank?.iban ?: inLedger?.iban.orEmpty()
        Mismatch(id, iban, inBank?.balanceMinor, inLedger?.balanceMinor)
            .takeIf { inBank?.balanceMinor != inLedger?.balanceMinor }
    }.sortedBy { it.iban }
}

/**
 * Checks account-service's balances against the ledger. The ledger books a payment a moment after
 * account-service, so a payment on its way shows up as a difference for one run. Only the same difference
 * two runs in a row counts as a mismatch. An account with steady traffic changes between runs, so it
 * doesn't raise false alarms either.
 */
class Reconciler(
    private val source: BalanceSource,
    private val repository: ReconciliationRepository,
    private val clock: Clock = Clock.systemUTC(),
) {
    private var lastSeen: Set<Mismatch> = emptySet()

    suspend fun runOnce(): ReconciliationRun {
        val bank = source.balances()
        val ledger = repository.customerBalances()
        val found = differences(bank, ledger)
        val confirmed = found.filter { it in lastSeen }
        lastSeen = found.toSet()

        val accounts = (bank.map { it.accountId } + ledger.map { it.accountId }).toSet().size
        val run = ReconciliationRun(clock.instant(), accounts, confirmed)
        repository.save(run)
        confirmed.forEach {
            log.error(
                "Reconciliation mismatch on {} ({}): account-service {}, ledger {}",
                it.iban,
                it.accountId,
                it.accountServiceMinor,
                it.ledgerMinor,
            )
        }
        return run
    }
}

/**
 * What anyone may see: whether the books agree. Which accounts, and the amounts, are only in the log and
 * the database.
 */
@Serializable
data class ReconciliationStatusDto(val status: String, val checkedAt: String?, val accounts: Int, val mismatches: Int)

fun ReconciliationRun?.toStatus() = when {
    this == null -> ReconciliationStatusDto("NOT_RUN", null, 0, 0)
    else -> ReconciliationStatusDto(
        status = if (mismatches.isEmpty()) "OK" else "MISMATCH",
        checkedAt = checkedAt.toString(),
        accounts = accounts,
        mismatches = mismatches.size,
    )
}
