package no.nordicbank.ledger.persistence

import com.zaxxer.hikari.HikariDataSource
import no.nordicbank.security.testing.TestImages
import no.nordicbank.service.Database
import no.nordicbank.service.DatabaseSettings
import org.testcontainers.DockerClientFactory
import org.testcontainers.postgresql.PostgreSQLContainer

val dockerAvailable: Boolean by lazy {
    runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)
}

// One PostgreSQL for the ledger tests, migrated with the real scripts including the demo opening balances.
object TestDatabase {
    val dataSource: HikariDataSource by lazy {
        val postgres = PostgreSQLContainer(TestImages.POSTGRES).apply { start() }
        Database.createDataSource(
            DatabaseSettings(postgres.jdbcUrl, postgres.username, postgres.password, 5, demoData = true),
            "test",
        ).also { Database.migrate(it, includeDemoData = true) }
    }

    fun execute(sql: String) = dataSource.connection.use { connection ->
        connection.createStatement().use { it.execute(sql) }
    }

    fun long(sql: String): Long = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use {
                it.next()
                it.getLong(1)
            }
        }
    }
}
