package no.nordicbank.account

import com.auth0.jwk.JwkProvider
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import no.nordicbank.account.crypto.PlainFields
import no.nordicbank.account.crypto.TransitFields
import no.nordicbank.account.crypto.encryptExisting
import no.nordicbank.account.outbox.KafkaEventSender
import no.nordicbank.account.outbox.OutboxPublisher
import no.nordicbank.account.persistence.JooqAccountRepository
import no.nordicbank.account.persistence.JooqAuditLog
import no.nordicbank.account.persistence.JooqPayeeRepository
import no.nordicbank.account.persistence.JooqPaymentHistoryRepository
import no.nordicbank.account.persistence.JooqPaymentLimitRepository
import no.nordicbank.account.persistence.JooqPaymentRepository
import no.nordicbank.account.persistence.JooqSupportAccessRepository
import no.nordicbank.account.web.configureRouting
import no.nordicbank.security.DpopConfig
import no.nordicbank.security.dpop.DpopVerifier
import no.nordicbank.security.dpop.RedisReplayCache
import no.nordicbank.security.dpop.ReplayCache
import no.nordicbank.security.installJwtAuthentication
import no.nordicbank.security.keycloakJwkProvider
import no.nordicbank.security.ratelimit.InMemoryRateLimiter
import no.nordicbank.security.ratelimit.RateLimiter
import no.nordicbank.security.ratelimit.RedisRateLimiter
import no.nordicbank.service.Database
import no.nordicbank.service.Metrics
import no.nordicbank.service.OpenBao
import no.nordicbank.service.configureHttp

fun Application.module() {
    val settings = AppSettings.load(environment.config)
    val dataSource = Database.createDataSource(settings.database, "account-service")
    Database.migrate(dataSource, includeDemoData = settings.database.demoData)
    // With OpenBao, personal data is encrypted with its transit engine. Without it, run by hand, it is stored as is.
    val cipher = settings.database.openBao
        ?.let { TransitFields(OpenBao(it.address, it.role, it.keyStore, it.keyStorePassword)) }
        ?: PlainFields
    encryptExisting(dataSource, cipher)
    val replayCache = RedisReplayCache(settings.redis)
    val rateLimiter = RedisRateLimiter(settings.redis, prefix = "ratelimit:account-service")
    // Kafka being down doesn't stop payments. Events wait in the outbox until it is back.
    val eventSender = KafkaEventSender(settings.kafka)
    val publisher = OutboxPublisher(dataSource, eventSender)
    val outbox = publisher.start(this)
    val pending = Metrics.gauge("nordicbank.outbox.pending", "Events in the outbox not sent to Kafka yet") {
        publisher.pending()
    }
    monitor.subscribe(ApplicationStopping) { outbox.cancel() }
    monitor.subscribe(ApplicationStopped) {
        pending.close()
        eventSender.close()
        replayCache.close()
        rateLimiter.close()
        dataSource.close()
    }

    accountModule(
        settings = settings,
        jwkProvider = keycloakJwkProvider(settings.jwt.jwksUrl),
        repositories = Repositories(
            accounts = JooqAccountRepository(dataSource, cipher),
            payments = JooqPaymentRepository(dataSource),
            limits = JooqPaymentLimitRepository(dataSource),
            history = JooqPaymentHistoryRepository(dataSource),
            audit = JooqAuditLog(dataSource),
            payees = JooqPayeeRepository(dataSource, cipher = cipher),
            support = JooqSupportAccessRepository(dataSource, settings.support),
        ),
        replayCache = replayCache,
        rateLimiter = rateLimiter,
    )
}

// Separate from module() so tests can pass in fakes.
fun Application.accountModule(
    settings: AppSettings,
    jwkProvider: JwkProvider,
    repositories: Repositories,
    replayCache: ReplayCache,
    rateLimiter: RateLimiter = InMemoryRateLimiter(),
) {
    configureHttp()
    installJwtAuthentication(settings.jwt, jwkProvider, DpopConfig(DpopVerifier(replayCache), settings.publicBaseUrl))
    configureRouting(repositories, settings.stepUp, settings.rateLimit, rateLimiter) {
        repositories.accounts.isHealthy() && replayCache.isHealthy()
    }
}
