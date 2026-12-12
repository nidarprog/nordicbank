package no.nordicbank.account.persistence

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.nordicbank.account.payment.HistoryCursor
import no.nordicbank.account.payment.HistoryEntry
import no.nordicbank.account.payment.HistoryPage
import no.nordicbank.account.payment.PaymentHistoryRepository
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

class JooqPaymentHistoryRepository(private val dataSource: DataSource) : PaymentHistoryRepository {
    override suspend fun history(ownerId: UUID, iban: String, before: HistoryCursor?, limit: Int): HistoryPage? =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection ->
                val dsl = DSL.using(connection, SQLDialect.POSTGRES)
                // The owner is part of the lookup, so someone else's account looks the same as no account.
                val account = dsl.resultQuery("select id from account where iban = ? and owner_id = ?", iban, ownerId)
                    .fetchOne { it.get(0, UUID::class.java) }
                    ?: return@use null

                val params = mutableListOf<Any>(account, account, account, account)
                if (before != null) {
                    params += before.createdAt.toString()
                    params += before.id
                }
                // One more than asked for, to know if there is another page.
                params += limit + 1
                val rows = dsl.resultQuery(query(before != null), *params.toTypedArray()).fetch { record ->
                    HistoryEntry(
                        id = record.get("id", UUID::class.java),
                        incoming = record.get("incoming", Boolean::class.javaObjectType),
                        counterpartIban = record.get("counterpart", String::class.java),
                        amountMinor = record.get("amount_minor", Long::class.javaObjectType),
                        currency = record.get("currency", String::class.java).trim(),
                        message = record.get("message", String::class.java),
                        createdAt = record.get("created_at", OffsetDateTime::class.java).toInstant(),
                    )
                }
                val page = rows.take(limit)
                val last = page.lastOrNull()?.takeIf { rows.size > limit }
                HistoryPage(page, last?.let { HistoryCursor(it.createdAt, it.id) })
            }
        }

    private fun query(afterCursor: Boolean) = """
        select p.id, p.created_at, p.amount_minor, p.currency, p.message,
               p.to_account_id = ? as incoming,
               case when p.to_account_id = ? then f.iban else t.iban end as counterpart
        from payment p
        join account f on f.id = p.from_account_id
        join account t on t.id = p.to_account_id
        where (p.from_account_id = ? or p.to_account_id = ?)
        ${if (afterCursor) "and (p.created_at, p.id) < (?::timestamptz, ?)" else ""}
        order by p.created_at desc, p.id desc
        limit ?
    """.trimIndent()
}
