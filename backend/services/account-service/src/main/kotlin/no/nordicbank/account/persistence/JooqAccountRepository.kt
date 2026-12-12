package no.nordicbank.account.persistence

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.nordicbank.account.Account
import no.nordicbank.account.AccountRepository
import no.nordicbank.account.crypto.FieldCipher
import no.nordicbank.account.crypto.PlainFields
import org.jooq.Condition
import org.jooq.Field
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.util.UUID
import javax.sql.DataSource

/**
 * jOOQ without code generation for now; generated table classes come once the schema grows.
 * All values are bound as parameters, never concatenated into SQL.
 */
class JooqAccountRepository(private val dataSource: DataSource, private val cipher: FieldCipher = PlainFields) :
    AccountRepository {
    private val account = DSL.table(DSL.name("account"))
    private val id = DSL.field(DSL.name("id"), SQLDataType.UUID)
    private val ownerId = DSL.field(DSL.name("owner_id"), SQLDataType.UUID)
    private val iban = DSL.field(DSL.name("iban"), SQLDataType.VARCHAR)
    private val name = DSL.field(DSL.name("name"), SQLDataType.VARCHAR)
    private val currency = DSL.field(DSL.name("currency"), SQLDataType.CHAR)
    private val balanceMinor = DSL.field(DSL.name("balance_minor"), SQLDataType.BIGINT)

    override suspend fun findByOwner(ownerId: UUID): List<Account> = accounts(this.ownerId.eq(ownerId), name)

    override suspend fun all(): List<Account> = accounts(DSL.noCondition(), iban)

    // The name is encrypted, so the database can't sort by it. Sorted here once it is readable again.
    private suspend fun accounts(condition: Condition, order: Field<*>) = withContext(Dispatchers.IO) {
        val rows = dataSource.connection.use { connection ->
            DSL.using(connection, SQLDialect.POSTGRES)
                .select(id, ownerId, iban, name, currency, balanceMinor)
                .from(account)
                .where(condition)
                .orderBy(order)
                .fetch()
        }
        val names = cipher.open(rows.map { it[ownerId] to it[name] })
        val found = rows.zip(names) { record, plainName ->
            Account(
                id = record[id],
                iban = record[iban],
                name = plainName,
                currency = record[currency].trim(),
                balanceMinor = record[balanceMinor],
            )
        }
        if (order == name) found.sortedBy { it.name } else found
    }

    override suspend fun isHealthy(): Boolean = withContext(Dispatchers.IO) {
        runCatching { dataSource.connection.use { it.isValid(2) } }.getOrDefault(false)
    }
}
