package no.nordicbank.portal

import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.SecurityContext
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import no.nordicbank.portal.apps.ConnectedApps
import no.nordicbank.portal.apps.KeycloakApps
import no.nordicbank.portal.bank.BankApi
import no.nordicbank.portal.bank.BankClient
import no.nordicbank.portal.events.IncomingPayments
import no.nordicbank.portal.events.PaymentEventReader
import no.nordicbank.portal.oidc.IdTokenVerifier
import no.nordicbank.portal.oidc.IdentityProvider
import no.nordicbank.portal.oidc.KeycloakClient
import no.nordicbank.portal.session.RedisSessionStore
import no.nordicbank.portal.session.Sessions
import no.nordicbank.portal.web.PortalRoutes
import no.nordicbank.portal.web.SecurityHeaders
import no.nordicbank.security.client.ClientKeys
import no.nordicbank.security.ratelimit.InMemoryRateLimiter
import no.nordicbank.security.ratelimit.RateLimiter
import no.nordicbank.security.ratelimit.RedisRateLimiter
import no.nordicbank.service.configureHttp
import no.nordicbank.service.healthRoutes
import java.net.URI
import kotlin.concurrent.thread

fun Application.module() {
    val settings = AppSettings.load(environment.config)
    val keys = ClientKeys()
    val store = RedisSessionStore(settings.redis)
    val limiter = RedisRateLimiter(settings.redis, prefix = "${settings.keyPrefix}:ratelimit")
    val incoming = IncomingPayments()
    // Staff don't get the notices about money coming in, so the support app doesn't read Kafka.
    val reader = settings.kafka?.takeUnless { settings.oidc.staff }?.let { PaymentEventReader(it, incoming) }
    reader?.let { thread(name = "payment-events", isDaemon = true) { it.run() } }
    monitor.subscribe(ApplicationStopped) {
        reader?.stop()
        store.close()
        limiter.close()
    }

    val keycloakKeys = JWKSourceBuilder.create<SecurityContext>(URI(settings.oidc.jwksEndpoint).toURL()).build()
    val idTokens = IdTokenVerifier(keycloakKeys, settings.oidc.issuer, settings.oidc.clientId)
    val identity = KeycloakClient(settings.oidc, keys, idTokens)
    val bank = BankClient(settings.accounts, settings.ledger, keys.dpop)

    val apps = KeycloakApps(settings.oidc.applicationsEndpoint, keys.dpop)

    portalModule(settings, identity, bank, apps, Sessions(store, settings.keyPrefix), keys, limiter, incoming)
}

// Separate from module() so tests can pass in fakes.
fun Application.portalModule(
    settings: AppSettings,
    identity: IdentityProvider,
    bank: BankApi,
    apps: ConnectedApps,
    sessions: Sessions,
    keys: ClientKeys,
    limiter: RateLimiter = InMemoryRateLimiter(),
    incoming: IncomingPayments = IncomingPayments(),
) {
    configureHttp()
    install(SecurityHeaders)
    val routes = PortalRoutes(settings, identity, bank, apps, sessions, keys, limiter, incoming)
    routing {
        healthRoutes { sessions.isHealthy() }
        routes.install(this)
    }
}
