package no.nordicbank.portal.web

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import no.nordicbank.portal.AppSettings
import no.nordicbank.portal.apps.ConnectedApps
import no.nordicbank.portal.bank.BankApi
import no.nordicbank.portal.bank.Money
import no.nordicbank.portal.bank.RateLimitedException
import no.nordicbank.portal.bank.ServiceException
import no.nordicbank.portal.bank.TokenRejectedException
import no.nordicbank.portal.events.IncomingPayments
import no.nordicbank.portal.oidc.AuthorizationRequest
import no.nordicbank.portal.oidc.IdentityProvider
import no.nordicbank.portal.oidc.OidcException
import no.nordicbank.portal.oidc.Pkce
import no.nordicbank.portal.oidc.RandomToken
import no.nordicbank.portal.session.PendingLogin
import no.nordicbank.portal.session.Session
import no.nordicbank.portal.session.SessionManager
import no.nordicbank.portal.session.Sessions
import no.nordicbank.security.client.ClientKeys
import no.nordicbank.security.ratelimit.RateLimiter
import no.nordicbank.security.ratelimit.RateRule
import no.nordicbank.security.ratelimit.withinRateLimit
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.time.Duration

@Serializable
data class Me(val name: String)

/** One account as the portal shows it: the balance from account-service next to the ledger's. */
@Serializable
data class AccountView(
    val id: String,
    val iban: String,
    val name: String,
    val balance: Money,
    val ledgerBalance: Money?,
)

class PortalRoutes(
    private val settings: AppSettings,
    private val identity: IdentityProvider,
    private val bank: BankApi,
    private val apps: ConnectedApps,
    private val sessions: Sessions,
    private val keys: ClientKeys,
    private val limiter: RateLimiter,
    private val incoming: IncomingPayments,
) {
    private val log = LoggerFactory.getLogger(PortalRoutes::class.java)
    private val manager = SessionManager(sessions, identity, keys.dpop.thumbprint, staff = settings.oidc.staff)

    // Browsers don't keep cookies apart by port, so on localhost the support app needs names of its own.
    private val sessionCookie = if (settings.oidc.staff) STAFF_SESSION_COOKIE else SESSION_COOKIE
    private val loginCookie = if (settings.oidc.staff) STAFF_LOGIN_COOKIE else LOGIN_COOKIE

    fun install(route: Route) = with(route) {
        // Keycloak fetches the portal's public key from here to check its client assertions.
        get("/.well-known/jwks.json") {
            call.respondText(keys.publicJwks(), ContentType.parse("application/jwk-set+json"))
        }
        get("/login") { call.startLogin() }
        get("/callback") { call.finishLogin() }
        post("/logout") { call.logout() }
        get("/api/me") { call.withSession { call.respond(Me(it.name)) } }
        if (settings.oidc.staff) staffApi(this) else customerApi(this)
    }

    private fun customerApi(route: Route) = with(route) {
        get("/api/accounts") { call.withSession { call.respond(accounts(it)) } }
        post("/api/payments") { call.withSession { call.pay(bank, it) } }
        get("/api/payment-limit") {
            call.withSession { call.respondText(bank.paymentLimit(it.accountToken), ContentType.Application.Json) }
        }
        put("/api/payment-limit") { call.withSession { call.setPaymentLimit(bank, it) } }
        get("/api/accounts/{iban}/payments") { call.withSession { call.paymentHistory(bank, it) } }
        get("/api/payees") {
            call.withSession {
                val answer = bank.payees(it.accountToken)
                call.respondText(answer.body, ContentType.Application.Json, HttpStatusCode.fromValue(answer.status))
            }
        }
        post("/api/payees") { call.withSession { call.addPayee(bank, it) } }
        delete("/api/payees/{id}") { call.withSession { call.removePayee(bank, it) } }
        get("/api/apps") { call.withSession { call.respond(apps.list(it.appsToken)) } }
        delete("/api/apps/{clientId}") { call.withSession { call.revokeApp(apps, it) } }
        get("/api/events") { call.withSession { call.streamIncoming(incoming, it) } }
        get("/api/activity") {
            call.withSession {
                val answer = bank.activity(it.accountToken)
                call.respondText(answer.body, ContentType.Application.Json, HttpStatusCode.fromValue(answer.status))
            }
        }
        get("/api/support-requests") {
            call.withSession {
                val answer = bank.supportRequests(it.accountToken)
                call.respondText(answer.body, ContentType.Application.Json, HttpStatusCode.fromValue(answer.status))
            }
        }
        post("/api/support-requests/{id}/{answer}") { call.withSession { call.answerSupportRequest(bank, it) } }
    }

    // The support app: access to a customer's data when the customer says yes, and the audit log for supervision.
    // account-service decides who may see what; this only passes the calls on with the staff's token.
    private fun staffApi(route: Route) = with(route) {
        get("/api/support/access") {
            call.withSession { call.relay(bank.staff(it.accountToken, "GET", "/support/access")) }
        }
        post("/api/support/access") {
            call.withSession {
                val body = call.receiveText()
                call.relay(bank.staff(it.accountToken, "POST", "/support/access", body))
            }
        }
        delete("/api/support/access/{id}") {
            call.withSession { session ->
                val id = call.uuidParameter("id") ?: return@withSession call.badRequest()
                call.relay(bank.staff(session.accountToken, "DELETE", "/support/access/$id"))
            }
        }
        get("/api/support/access/{id}/accounts") {
            call.withSession { session ->
                val id = call.uuidParameter("id") ?: return@withSession call.badRequest()
                call.relay(bank.staff(session.accountToken, "GET", "/support/access/$id/accounts"))
            }
        }
        get("/api/support/access/{id}/accounts/{account}/payments") {
            call.withSession { session ->
                val path = call.staffPaymentsPath() ?: return@withSession call.badRequest()
                call.relay(bank.staff(session.accountToken, "GET", path))
            }
        }
        get("/api/audit") {
            call.withSession { session ->
                val query = call.auditQuery() ?: return@withSession call.badRequest()
                call.relay(bank.staff(session.accountToken, "GET", "/audit$query"))
            }
        }
        get("/api/audit/check") { call.withSession { call.relay(bank.staff(it.accountToken, "GET", "/audit/check")) } }
    }

    // The browser's address. The web container in front sets X-Forwarded-For to it, and nothing else reaches
    // the portal from outside Docker. Without the header, as in the tests, it is whoever connected.
    private fun ApplicationCall.clientAddress() =
        request.headers["X-Forwarded-For"]?.substringAfterLast(',')?.trim()?.takeIf { it.isNotEmpty() }
            ?: request.origin.remoteAddress

    private suspend fun ApplicationCall.startLogin() {
        // Each start makes a PAR request to Keycloak and an entry in Redis, before anyone has logged in.
        if (!withinRateLimit(limiter, LOGIN_RULE, clientAddress())) return
        // step_up: the customer must type the password again, used before large payments.
        val maxAge = if (request.queryParameters["step_up"] != null) 0L else null
        val pending = PendingLogin(RandomToken.next(), RandomToken.next(), RandomToken.next(), maxAge)
        val url = identity.authorizationUrl(
            AuthorizationRequest(pending.state, pending.nonce, Pkce.challenge(pending.verifier), maxAge),
        )
        setCookie(loginCookie, sessions.startLogin(pending), settings.secureCookies, Sessions.LOGIN_TTL)
        respondRedirect(url)
    }

    private suspend fun ApplicationCall.finishLogin() {
        val params = request.queryParameters
        val pending = request.cookies[loginCookie]?.let { sessions.finishLogin(it) }
        clearCookie(loginCookie)
        val code = params["code"]
        val problem = when {
            pending == null -> "login_expired"
            !sameSecret(params["state"], pending.state) -> "state_mismatch"
            // RFC 9207: the response must come from our issuer, not one an attacker mixed in.
            params["iss"] != settings.oidc.issuer -> "issuer_mismatch"
            code == null -> "login_failed"
            else -> null
        }
        if (pending == null || code == null || problem != null) {
            log.info("Login callback refused: {} {}", problem, params["error"].orEmpty())
            respondRedirect(LOGIN_FAILED)
            return
        }
        try {
            val tokens = identity.exchangeCode(code, pending.verifier)
            val idToken = tokens.idToken ?: throw OidcException("no ID token")
            val claims = identity.verifyIdToken(idToken, pending.nonce, pending.maxAge)
            // A new id for every login, so an id planted before login is worth nothing. The old session goes.
            request.cookies[sessionCookie]?.let { sessions.end(it) }
            setCookie(sessionCookie, sessions.create(manager.newSession(claims, tokens)), settings.secureCookies)
            respondRedirect("/")
        } catch (e: OidcException) {
            log.warn("Login failed: {}", e.message)
            respondRedirect(LOGIN_FAILED)
        }
    }

    private suspend fun ApplicationCall.logout() {
        if (!requireSameOrigin()) return
        request.cookies[sessionCookie]?.let { id ->
            sessions.find(id)?.let { session ->
                try {
                    identity.logout(session.refreshToken)
                } catch (e: OidcException) {
                    log.warn("Keycloak logout failed, ending the portal session anyway: {}", e.message)
                }
            }
            sessions.end(id)
        }
        clearCookie(sessionCookie)
        respond(HttpStatusCode.NoContent)
    }

    private suspend fun ApplicationCall.withSession(block: suspend (Session) -> Unit) {
        if (!requireSameOrigin()) return
        val id = request.cookies[sessionCookie]
        val session = manager.current(id)
        if (id == null || session == null) {
            clearCookie(sessionCookie)
            respond(HttpStatusCode.Unauthorized, mapOf("error" to "not_logged_in"))
            return
        }
        try {
            block(session)
        } catch (e: TokenRejectedException) {
            log.info("Service refused the session's token, ending it: {}", e.message)
            sessions.end(id)
            clearCookie(sessionCookie)
            respond(HttpStatusCode.Unauthorized, mapOf("error" to "not_logged_in"))
        } catch (e: RateLimitedException) {
            log.info("Rate limited: {}", e.message)
            response.header(HttpHeaders.RetryAfter, e.retryAfter)
            respond(HttpStatusCode.TooManyRequests, mapOf("error" to "rate_limited"))
        } catch (e: ServiceException) {
            log.warn("Service call failed: {}", e.message)
            respond(HttpStatusCode.BadGateway, mapOf("error" to "service_unavailable"))
        }
    }

    private suspend fun accounts(session: Session): List<AccountView> = coroutineScope {
        val accounts = async { bank.accounts(session.accountToken) }
        val ledger = async { bank.ledgerAccounts(session.ledgerToken) }
        val ledgerById = ledger.await().associateBy { it.accountId }
        accounts.await().map {
            AccountView(it.id, it.iban, it.name, it.balance, ledgerById[it.id]?.balance)
        }
    }

    private fun sameSecret(a: String?, b: String) = a != null && MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    private companion object {
        // The page shows a message for this. Why it failed is only in the log.
        const val LOGIN_FAILED = "/?login=failed"

        // Logins started from one address. Behind a proxy that would be the proxy's address, see ADR 0018.
        val LOGIN_RULE = RateRule("login", 20, Duration.ofMinutes(1))
    }
}
