package no.nordicbank.account.persistence

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.Outcomes
import no.nordicbank.account.audit.Requester
import no.nordicbank.account.crypto.FieldCipher
import no.nordicbank.account.crypto.PlainFields
import no.nordicbank.account.payee.AddPayee
import no.nordicbank.account.payee.MAX_PAYEES
import no.nordicbank.account.payee.Payee
import no.nordicbank.account.payee.PayeeRepository
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.time.Clock
import java.util.UUID
import javax.sql.DataSource

class JooqPayeeRepository(
    private val dataSource: DataSource,
    private val clock: Clock = Clock.systemUTC(),
    private val cipher: FieldCipher = PlainFields,
) : PayeeRepository {
    private val payee = DSL.table(DSL.name("payee"))
    private val id = DSL.field(DSL.name("id"), SQLDataType.UUID)
    private val ownerId = DSL.field(DSL.name("owner_id"), SQLDataType.UUID)
    private val name = DSL.field(DSL.name("name"), SQLDataType.VARCHAR)
    private val iban = DSL.field(DSL.name("iban"), SQLDataType.VARCHAR)

    // Name and account number are encrypted, so they are sorted here, once they are readable again.
    override suspend fun list(ownerId: UUID): List<Payee> = withContext(Dispatchers.IO) {
        val rows = dataSource.connection.use { connection ->
            DSL.using(connection, SQLDialect.POSTGRES)
                .select(id, name, iban)
                .from(payee)
                .where(this@JooqPayeeRepository.ownerId.eq(ownerId))
                .fetch()
        }
        val opened = cipher.open(rows.flatMap { listOf(ownerId to it[name], ownerId to it[iban]) })
        rows.mapIndexed { index, row -> Payee(row[id], opened[index * 2], opened[index * 2 + 1]) }
            .sortedWith(compareBy({ it.name.lowercase() }, { it.iban }))
    }

    override suspend fun add(requester: Requester, name: String, iban: String): AddPayee = transaction { dsl ->
        // One customer's adds wait for each other, so two at once can't both get under the limit.
        dsl.execute("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", "payee:${requester.id}")
        val count = dsl.fetchCount(payee, ownerId.eq(requester.id))
        val saved = Payee(UUID.randomUUID(), name, iban)
        val (sealedName, sealedIban) = cipher.seal(listOf(requester.id to name, requester.id to iban))
        val inserted = if (count >= MAX_PAYEES) {
            -1
        } else {
            dsl.insertInto(payee)
                .set(id, saved.id)
                .set(ownerId, requester.id)
                .set(this.name, sealedName)
                .set(this.iban, sealedIban)
                .onConflictDoNothing()
                .execute()
        }
        when (inserted) {
            -1 -> AddPayee.Full
            0 -> AddPayee.AlreadySaved
            else -> {
                val details = mapOf("payee" to saved.id.toString(), "name" to name, "iban" to iban)
                AuditTable.append(dsl, AuditEvent(requester, AuditActions.PAYEE_ADDED, Outcomes.DONE, details), clock)
                AddPayee.Added(saved)
            }
        }
    }

    override suspend fun remove(requester: Requester, id: UUID): Boolean = transaction { dsl ->
        val removed = dsl.deleteFrom(payee)
            .where(this.id.eq(id).and(ownerId.eq(requester.id)))
            .returning(name, iban)
            .fetchOne()
        if (removed != null) {
            val (plainName, plainIban) = cipher.open(
                listOf(requester.id to removed[name], requester.id to removed[iban]),
            )
            val details = mapOf("payee" to id.toString(), "name" to plainName, "iban" to plainIban)
            AuditTable.append(dsl, AuditEvent(requester, AuditActions.PAYEE_REMOVED, Outcomes.DONE, details), clock)
        }
        removed != null
    }

    private suspend fun <T> transaction(block: (DSLContext) -> T): T = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            DSL.using(connection, SQLDialect.POSTGRES).transactionResult { config -> block(config.dsl()) }
        }
    }
}
