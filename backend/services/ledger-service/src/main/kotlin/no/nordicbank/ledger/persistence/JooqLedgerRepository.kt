package no.nordicbank.ledger.persistence

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.nordicbank.ledger.AccountBalance
import no.nordicbank.ledger.JournalEntry
import no.nordicbank.ledger.LedgerRepository
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

class JooqLedgerRepository(private val dataSource: DataSource) : LedgerRepository {
    private val account = DSL.table(DSL.name("ledger_account"))
    private val accountId = DSL.field(DSL.name("id"), SQLDataType.UUID)
    private val kind = DSL.field(DSL.name("kind"), SQLDataType.VARCHAR)
    private val name = DSL.field(DSL.name("name"), SQLDataType.VARCHAR)
    private val iban = DSL.field(DSL.name("iban"), SQLDataType.VARCHAR)
    private val ownerId = DSL.field(DSL.name("owner_id"), SQLDataType.UUID)
    private val currency = DSL.field(DSL.name("currency"), SQLDataType.CHAR)

    private val entry = DSL.table(DSL.name("journal_entry"))
    private val entryId = DSL.field(DSL.name("id"), SQLDataType.UUID)
    private val eventId = DSL.field(DSL.name("event_id"), SQLDataType.UUID)
    private val description = DSL.field(DSL.name("description"), SQLDataType.VARCHAR)
    private val occurredAt = DSL.field(DSL.name("occurred_at"), SQLDataType.TIMESTAMPWITHTIMEZONE)

    private val posting = DSL.table(DSL.name("posting"))
    private val postingEntry = DSL.field(DSL.name("entry_id"), SQLDataType.UUID)
    private val postingAccount = DSL.field(DSL.name("account_id"), SQLDataType.UUID)
    private val amountMinor = DSL.field(DSL.name("amount_minor"), SQLDataType.BIGINT)
    private val postingCurrency = DSL.field(DSL.name("currency"), SQLDataType.CHAR)

    override fun record(entry: JournalEntry): Boolean = dataSource.connection.use { connection ->
        DSL.using(connection, SQLDialect.POSTGRES).transactionResult { config -> config.dsl().book(entry) }
    }

    private fun DSLContext.book(journal: JournalEntry): Boolean {
        val id = UUID.randomUUID()
        // The unique event_id is what makes redelivery harmless: the second insert does nothing.
        val inserted = insertInto(entry)
            .set(entryId, id)
            .set(eventId, journal.eventId)
            .set(description, journal.description)
            .set(occurredAt, OffsetDateTime.ofInstant(journal.occurredAt, ZoneOffset.UTC))
            .onConflict(eventId)
            .doNothing()
            .execute()
        if (inserted == 0) return false

        journal.postings.map { it.account }.distinct().forEach {
            insertInto(account)
                .set(accountId, it.id)
                .set(kind, "CUSTOMER")
                .set(name, "Customer account")
                .set(iban, it.iban)
                .set(ownerId, it.ownerId)
                .set(currency, it.currency)
                .onConflict(accountId)
                .doNothing()
                .execute()
        }
        journal.postings.forEach {
            insertInto(posting)
                .set(postingEntry, id)
                .set(postingAccount, it.account.id)
                .set(amountMinor, it.amountMinor)
                .set(postingCurrency, it.account.currency)
                .execute()
        }
        return true
    }

    // Balance is never stored. It is the sum of the account's postings.
    override suspend fun balances(ownerId: UUID): List<AccountBalance> = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            val id = DSL.field(DSL.name("a", "id"), SQLDataType.UUID)
            val ibanOf = DSL.field(DSL.name("a", "iban"), SQLDataType.VARCHAR)
            val currencyOf = DSL.field(DSL.name("a", "currency"), SQLDataType.CHAR)
            val owner = DSL.field(DSL.name("a", "owner_id"), SQLDataType.UUID)
            val postedTo = DSL.field(DSL.name("p", "account_id"), SQLDataType.UUID)
            val amount = DSL.field(DSL.name("p", "amount_minor"), SQLDataType.BIGINT)
            val total = DSL.coalesce(DSL.sum(amount), DSL.inline(0.toBigDecimal()))
            DSL.using(connection, SQLDialect.POSTGRES)
                .select(id, ibanOf, currencyOf, total)
                .from(account.`as`("a"))
                .leftJoin(posting.`as`("p")).on(postedTo.eq(id))
                .where(owner.eq(ownerId))
                .groupBy(id, ibanOf, currencyOf)
                .orderBy(ibanOf)
                .fetch { AccountBalance(it[id], it[ibanOf], it[currencyOf].trim(), it[total].longValueExact()) }
        }
    }

    override suspend fun isHealthy(): Boolean = withContext(Dispatchers.IO) {
        runCatching { dataSource.connection.use { it.isValid(2) } }.getOrDefault(false)
    }
}
