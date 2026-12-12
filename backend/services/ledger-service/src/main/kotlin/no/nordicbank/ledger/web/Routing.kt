package no.nordicbank.ledger.web

import io.ktor.http.ContentType
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import no.nordicbank.ledger.Backends
import no.nordicbank.ledger.reconcile.toStatus
import no.nordicbank.ledger.toDto
import no.nordicbank.security.KEYCLOAK_AUTH
import no.nordicbank.security.ratelimit.RateLimitSettings
import no.nordicbank.security.ratelimit.RateLimiter
import no.nordicbank.security.ratelimit.SubjectRateLimit
import no.nordicbank.security.requireRole
import no.nordicbank.security.subjectId
import no.nordicbank.service.healthRoutes

const val CUSTOMER_ROLE = "customer"

fun Application.configureRouting(
    backends: Backends,
    rateLimit: RateLimitSettings,
    rateLimiter: RateLimiter,
    isReady: suspend () -> Boolean,
) {
    routing {
        healthRoutes(isReady)
        // Whether the last reconciliation found the books in agreement. Only counts, for monitoring.
        // Which accounts differ, and by how much, is in the log and the ledger's database.
        get("/health/reconciliation") { call.respond(backends.reconciliations.latest().toStatus()) }
        // Keycloak checks the ledger's client assertions with this key.
        get("/.well-known/jwks.json") {
            call.respondText(backends.publicJwks, ContentType.parse("application/jwk-set+json"))
        }

        authenticate(KEYCLOAK_AUTH) {
            install(SubjectRateLimit) {
                limiter = rateLimiter
                settings = rateLimit
            }
            // Balances computed from postings. Should always match account-service; e2e checks that.
            get("/ledger/accounts") {
                val principal = call.requireRole(CUSTOMER_ROLE) ?: return@get
                call.respond(backends.ledger.balances(principal.subjectId()).map { it.toDto() })
            }
        }
    }
}
