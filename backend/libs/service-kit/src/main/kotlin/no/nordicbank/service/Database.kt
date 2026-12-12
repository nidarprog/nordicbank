package no.nordicbank.service

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

data class DatabaseSettings(
    val url: String,
    val user: String,
    val password: String,
    val maxPoolSize: Int,
    val demoData: Boolean,
    // Set when OpenBao makes the database users. user and password are then not used.
    val openBao: OpenBaoDatabase? = null,
)

object Database {
    private val log = LoggerFactory.getLogger(Database::class.java)

    fun createDataSource(settings: DatabaseSettings, poolName: String): HikariDataSource {
        val openBao = settings.openBao ?: return HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = settings.url
                username = settings.user
                password = settings.password
                maximumPoolSize = settings.maxPoolSize
                this.poolName = poolName
            },
        )
        val client = OpenBao(openBao.address, openBao.role, openBao.keyStore, openBao.keyStorePassword)
        val first = client.databaseCredentials(openBao.role)
        val dataSource = HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = settings.url
                username = first.user
                password = first.password
                maximumPoolSize = settings.maxPoolSize
                this.poolName = poolName
                // The user from OpenBao is a member of the role that owns the tables, and works as that role.
                // Tables made by Flyway then belong to the owner, not to a user that is gone in an hour.
                connectionInitSql = "SET ROLE ${openBao.ownerRole}"
            },
        )
        log.info("database user {} from OpenBao, for {}", first.user, first.lease)
        keepFresh(dataSource, client, openBao.role, first)
        return dataSource
    }

    // Moves the pool to a new user when two thirds of the old one's time have gone. Connections still in use
    // finish on the old user and are closed when they come back; OpenBao drops the old user when it runs out.
    private fun keepFresh(dataSource: HikariDataSource, client: OpenBao, role: String, first: DatabaseCredentials) {
        val scheduler = Executors.newSingleThreadScheduledExecutor {
            Thread(it, "database-credentials").apply { isDaemon = true }
        }
        fun renewIn(credentials: DatabaseCredentials) = credentials.lease.toMillis() * RENEW_AT_PERCENT / PERCENT

        fun renew() {
            val next = runCatching { client.databaseCredentials(role) }
                .onFailure { log.warn("could not get a new database user from OpenBao, trying again soon", it) }
                .getOrNull()
            if (next == null) {
                scheduler.schedule(::renew, RETRY_SECONDS, TimeUnit.SECONDS)
                return
            }
            dataSource.hikariConfigMXBean.setUsername(next.user)
            dataSource.hikariConfigMXBean.setPassword(next.password)
            dataSource.hikariPoolMXBean?.softEvictConnections()
            log.info("database user {} from OpenBao, for {}", next.user, next.lease)
            scheduler.schedule(::renew, renewIn(next), TimeUnit.MILLISECONDS)
        }
        scheduler.schedule(::renew, renewIn(first), TimeUnit.MILLISECONDS)
    }

    private const val RETRY_SECONDS = 30L
    private const val RENEW_AT_PERCENT = 66L
    private const val PERCENT = 100L

    // Demo data is only loaded when includeDemoData is true. It is numbered 1000 and up so it runs after the
    // schema, which means a database with demo data has already passed any new schema migration's number.
    // outOfOrder lets those still run there. Without demo data the order stays strict.
    fun migrate(dataSource: DataSource, includeDemoData: Boolean) {
        val locations = buildList {
            add("classpath:db/migration")
            if (includeDemoData) add("classpath:db/demo")
        }
        Flyway.configure()
            .dataSource(dataSource)
            .locations(*locations.toTypedArray())
            .outOfOrder(includeDemoData)
            .load()
            .migrate()
    }
}
