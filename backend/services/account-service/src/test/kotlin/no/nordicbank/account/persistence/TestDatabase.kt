package no.nordicbank.account.persistence

import com.zaxxer.hikari.HikariDataSource
import no.nordicbank.security.testing.TestImages
import no.nordicbank.service.Database
import no.nordicbank.service.DatabaseSettings
import org.testcontainers.DockerClientFactory
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

val dockerAvailable: Boolean by lazy {
    runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)
}

// One PostgreSQL for the payment tests, migrated with the real Flyway scripts.
// Every test makes its own accounts, so tests don't depend on each other's balances.
object TestDatabase {
    private val ibanCounter = AtomicLong(1_000_000)

    val dataSource: HikariDataSource by lazy {
        val postgres = PostgreSQLContainer(TestImages.POSTGRES).apply { start() }
        Database.createDataSource(
            DatabaseSettings(postgres.jdbcUrl, postgres.username, postgres.password, 10, demoData = false),
            "test",
        ).also { Database.migrate(it, includeDemoData = false) }
    }

    fun newAccount(owner: UUID, balanceMinor: Long, currency: String = "NOK"): String {
        val iban = "NO99" + ibanCounter.incrementAndGet().toString().padStart(11, '0')
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "insert into account (id, owner_id, iban, name, currency, balance_minor) values (?, ?, ?, ?, ?, ?)",
            ).use {
                it.setObject(1, UUID.randomUUID())
                it.setObject(2, owner)
                it.setString(3, iban)
                it.setString(4, "Test")
                it.setString(5, currency)
                it.setLong(6, balanceMinor)
                it.executeUpdate()
            }
        }
        return iban
    }

    fun balance(iban: String): Long = query("select balance_minor from account where iban = ?", iban)

    fun count(sql: String, vararg params: Any): Long = query(sql, *params)

    private fun query(sql: String, vararg params: Any): Long = dataSource.connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { result ->
                result.next()
                result.getLong(1)
            }
        }
    }
}
