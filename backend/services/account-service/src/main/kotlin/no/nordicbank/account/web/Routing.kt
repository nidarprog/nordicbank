package no.nordicbank.account.web

import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import no.nordicbank.account.Repositories
import no.nordicbank.account.StepUpSettings
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.Outcomes
import no.nordicbank.account.toBalanceDto
import no.nordicbank.account.toDto
import no.nordicbank.security.KEYCLOAK_AUTH
import no.nordicbank.security.ratelimit.RateLimitSettings
import no.nordicbank.security.ratelimit.RateLimiter
import no.nordicbank.security.ratelimit.SubjectRateLimit
import no.nordicbank.security.requireRole
import no.nordicbank.security.subjectId
import no.nordicbank.service.healthRoutes

const val CUSTOMER_ROLE = "customer"
const val RECONCILER_ROLE = "reconciler"

fun Application.configureRouting(
    repositories: Repositories,
    stepUp: StepUpSettings,
    rateLimit: RateLimitSettings,
    rateLimiter: RateLimiter,
    isReady: suspend () -> Boolean,
) {
    routing {
        healthRoutes(isReady)
        auditHealthRoutes(repositories.audit)

        authenticate(KEYCLOAK_AUTH) {
            install(SubjectRateLimit) {
                limiter = rateLimiter
                settings = rateLimit
            }
            // Owner comes from the token, never from the request.
            get("/accounts") {
                val principal = call.requireRole(CUSTOMER_ROLE) ?: return@get
                call.respond(repositories.accounts.findByOwner(principal.subjectId()).map { it.toDto() })
            }
            // Every account's balance, for the ledger to check against its postings. Only the ledger's
            // service account has the role. Customers and fintech clients get 403.
            get("/internal/balances") {
                val principal = call.requireRole(RECONCILER_ROLE) ?: return@get
                val balances = repositories.accounts.all().map { it.toBalanceDto() }
                val read = mapOf("accounts" to balances.size.toString())
                repositories.audit.record(
                    AuditEvent(call.requester(principal), AuditActions.ALL_BALANCES_READ, Outcomes.DONE, read),
                )
                call.respond(balances)
            }
            paymentRoutes(repositories.payments, repositories.limits, repositories.audit, stepUp)
            paymentLimitRoutes(repositories.limits, repositories.audit, stepUp)
            historyRoutes(repositories.history)
            payeeRoutes(repositories.payees)
            activityRoutes(repositories.audit)
            val support = with(repositories) { SupportRoutes(support, accounts, history, audit, stepUp) }
            support.staff(this)
            support.customer(this)
            supervisionRoutes(repositories.audit)
        }
    }
}
