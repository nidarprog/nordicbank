package no.nordicbank.ledger

import com.auth0.jwk.JwkProvider
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import no.nordicbank.ledger.events.KafkaDeadLetters
import no.nordicbank.ledger.events.LedgerConsumer
import no.nordicbank.ledger.events.PaymentEventHandler
import no.nordicbank.ledger.persistence.JooqLedgerRepository
import no.nordicbank.ledger.persistence.JooqReconciliationRepository
import no.nordicbank.ledger.reconcile.AccountServiceBalances
import no.nordicbank.ledger.reconcile.Reconciler
import no.nordicbank.ledger.reconcile.ReconciliationRepository
import no.nordicbank.ledger.reconcile.ServiceTokens
import no.nordicbank.ledger.reconcile.startReconciliation
import no.nordicbank.ledger.web.configureRouting
import no.nordicbank.security.DpopConfig
import no.nordicbank.security.client.ClientKeys
import no.nordicbank.security.dpop.DpopVerifier
import no.nordicbank.security.dpop.RedisReplayCache
import no.nordicbank.security.dpop.ReplayCache
import no.nordicbank.security.installJwtAuthentication
import no.nordicbank.security.keycloakJwkProvider
import no.nordicbank.security.ratelimit.InMemoryRateLimiter
import no.nordicbank.security.ratelimit.RateLimiter
import no.nordicbank.security.ratelimit.RedisRateLimiter
import no.nordicbank.service.Database
import no.nordicbank.service.configureHttp
import java.net.http.HttpClient
import java.time.Duration
import kotlin.concurrent.thread

fun Application.module() {
    val settings = AppSettings.load(environment.config)
    val dataSource = Database.createDataSource(settings.database, "ledger-service")
    Database.migrate(dataSource, includeDemoData = settings.database.demoData)
    val replayCache = RedisReplayCache(settings.redis)
    val rateLimiter = RedisRateLimiter(settings.redis, prefix = "ratelimit:ledger-service")
    val repository = JooqLedgerRepository(dataSource)

    val handler = PaymentEventHandler(repository)
    val deadLetters = KafkaDeadLetters(settings.kafka.connection)
    val consumer = LedgerConsumer(settings.kafka.connection, settings.kafka.groupId, handler, deadLetters)
    val consumerThread = thread(name = "ledger-consumer") { consumer.run() }
    monitor.subscribe(ApplicationStopping) {
        consumer.stop()
        consumerThread.join(STOP_TIMEOUT_MS)
        deadLetters.close()
    }
    monitor.subscribe(ApplicationStopped) {
        replayCache.close()
        rateLimiter.close()
        dataSource.close()
    }

    // The ledger's own keys, for its token to account-service. Keycloak reads the public one from
    // /.well-known/jwks.json, so there is no client secret.
    val keys = ClientKeys()
    val reconciliations = JooqReconciliationRepository(dataSource)
    val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS)).build()
    val config = settings.reconciliation
    val balances = AccountServiceBalances(config, ServiceTokens(config, keys, http), keys.dpop, http)
    val reconciliation = startReconciliation(Reconciler(balances, reconciliations), config.interval)
    monitor.subscribe(ApplicationStopping) { reconciliation.cancel() }

    val backends = Backends(repository, reconciliations, keys.publicJwks())
    ledgerModule(settings, keycloakJwkProvider(settings.jwt.jwksUrl), backends, replayCache, rateLimiter) {
        consumerThread.isAlive
    }
}

/** What the routes read from. Tests pass in fakes. */
class Backends(val ledger: LedgerRepository, val reconciliations: ReconciliationRepository, val publicJwks: String)

// Separate from module() so tests can pass in fakes.
fun Application.ledgerModule(
    settings: AppSettings,
    jwkProvider: JwkProvider,
    backends: Backends,
    replayCache: ReplayCache,
    rateLimiter: RateLimiter = InMemoryRateLimiter(),
    consumerAlive: () -> Boolean,
) {
    configureHttp()
    installJwtAuthentication(settings.jwt, jwkProvider, DpopConfig(DpopVerifier(replayCache), settings.publicBaseUrl))
    configureRouting(backends, settings.rateLimit, rateLimiter) {
        consumerAlive() && backends.ledger.isHealthy() && replayCache.isHealthy()
    }
}

private const val STOP_TIMEOUT_MS = 5_000L
private const val CONNECT_TIMEOUT_SECONDS = 5L
