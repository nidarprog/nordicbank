package no.nordicbank.ledger.persistence

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.nordicbank.ledger.AccountBalance
import no.nordicbank.ledger.reconcile.Mismatch
import no.nordicbank.ledger.reconcile.ReconciliationRepository
import no.nordicbank.ledger.reconcile.ReconciliationRun
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

class JooqReconciliationRepository(private val dataSource: DataSource) : ReconciliationRepository {
    override suspend fun customerBalances(): List<AccountBalance> = query { dsl ->
        dsl.resultQuery(
            """
            select a.id, a.iban, a.currency, coalesce(sum(p.amount_minor), 0) as balance
            from ledger_account a
            left join posting p on p.account_id = a.id
            where a.kind = 'CUSTOMER'
            group by a.id, a.iban, a.currency
            """.trimIndent(),
        ).fetch {
            AccountBalance(
                it.get("id", UUID::class.java),
                it.get("iban", String::class.java),
                it.get("currency", String::class.java).trim(),
                it.get("balance", Long::class.javaObjectType),
            )
        }
    }

    override suspend fun save(run: ReconciliationRun) = query { dsl ->
        dsl.transaction { config ->
            val tx = config.dsl()
            val id = tx.resultQuery(
                "insert into reconciliation_run (checked_at, accounts, mismatches) " +
                    "values (?::timestamptz, ?, ?) returning id",
                run.checkedAt.toString(),
                run.accounts,
                run.mismatches.size,
            ).fetchOne { it.get(0, Long::class.javaObjectType) }
            run.mismatches.forEach {
                tx.execute(
                    "insert into reconciliation_mismatch " +
                        "(run_id, account_id, iban, account_service_minor, ledger_minor) values (?, ?, ?, ?, ?)",
                    id,
                    it.accountId,
                    it.iban,
                    it.accountServiceMinor,
                    it.ledgerMinor,
                )
            }
        }
    }

    override suspend fun latest(): ReconciliationRun? = query { dsl ->
        val run = dsl.resultQuery("select id, checked_at, accounts from reconciliation_run order by id desc limit 1")
            .fetchOne() ?: return@query null
        val id = run.get("id", Long::class.javaObjectType)
        val mismatches = dsl.resultQuery(
            "select account_id, iban, account_service_minor, ledger_minor " +
                "from reconciliation_mismatch where run_id = ?",
            id,
        ).fetch {
            Mismatch(
                it.get("account_id", UUID::class.java),
                it.get("iban", String::class.java).orEmpty(),
                it.get("account_service_minor", Long::class.javaObjectType),
                it.get("ledger_minor", Long::class.javaObjectType),
            )
        }
        ReconciliationRun(
            run.get("checked_at", OffsetDateTime::class.java).toInstant(),
            run.get("accounts", Int::class.javaObjectType),
            mismatches,
        )
    }

    private suspend fun <T> query(block: (DSLContext) -> T): T = withContext(Dispatchers.IO) {
        dataSource.connection.use { block(DSL.using(it, SQLDialect.POSTGRES)) }
    }
}
