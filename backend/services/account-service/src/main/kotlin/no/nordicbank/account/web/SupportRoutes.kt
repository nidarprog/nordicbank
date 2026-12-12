package no.nordicbank.account.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import no.nordicbank.account.AccountRepository
import no.nordicbank.account.MoneyDto
import no.nordicbank.account.StepUpSettings
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.AuditLog
import no.nordicbank.account.audit.CUSTOMER_DETAIL
import no.nordicbank.account.audit.Outcomes
import no.nordicbank.account.payment.HistoryCursor
import no.nordicbank.account.payment.PaymentHistoryRepository
import no.nordicbank.account.payment.toDto
import no.nordicbank.account.support.AccessRequestDto
import no.nordicbank.account.support.ChangeAccess
import no.nordicbank.account.support.RequestAccess
import no.nordicbank.account.support.SupportAccess
import no.nordicbank.account.support.SupportAccessRepository
import no.nordicbank.account.support.maskIban
import no.nordicbank.account.support.toDto
import no.nordicbank.account.support.validated
import no.nordicbank.security.requireRecentLogin
import no.nordicbank.security.requireRole
import no.nordicbank.security.subjectId
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

const val SUPPORT_ROLE = "support"

/** The app customer support works in. Support may only come through it. */
const val SUPPORT_APP = "support-portal"

/** The acr Keycloak puts in staff tokens when the login had a one-time code after the password. */
const val MFA = "mfa"

private const val LIST_SIZE = 20
private const val SUPPORT_PAGE = 20
private const val MAX_STAFF_NAME = 100

/** One of the customer's accounts as support sees it: the number cut down to the last four. */
@Serializable
data class SupportAccountDto(val id: String, val iban: String, val name: String, val balance: MoneyDto)

class SupportRoutes(
    private val support: SupportAccessRepository,
    private val accounts: AccountRepository,
    private val history: PaymentHistoryRepository,
    private val audit: AuditLog,
    private val stepUp: StepUpSettings,
) {
    // Customer support. They ask with an account number the customer gives them, a case number and a reason,
    // and see nothing until the customer says yes. Then they can only read, for a while, with account numbers
    // cut down and payment messages left out. Every page they open is in the audit log, and the customer sees it.
    fun staff(route: Route) = with(route) {
        post("/support/access") {
            val principal = call.requireStaff() ?: return@post
            val request = runCatching { call.receive<AccessRequestDto>() }.getOrNull()?.validated()
                ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_request")
            when (val result = support.request(call.requester(principal), principal.staffName(), request)) {
                is RequestAccess.Requested -> call.respond(HttpStatusCode.Created, result.access.toDto(Instant.now()))
                is RequestAccess.AlreadyOpen -> call.respond(
                    HttpStatusCode.Conflict,
                    result.access.toDto(Instant.now()),
                )
                // The same answer for both, so support can't find out which account numbers exist by asking.
                RequestAccess.NoSuchAccount, RequestAccess.OwnAccount ->
                    call.error(HttpStatusCode.UnprocessableEntity, "access_not_possible")
            }
        }
        get("/support/access") {
            val principal = call.requireStaff() ?: return@get
            val now = Instant.now()
            call.respond(support.forStaff(principal.subjectId(), LIST_SIZE).map { it.toDto(now) })
        }
        delete("/support/access/{id}") {
            val principal = call.requireStaff() ?: return@delete
            val id = call.uuid("id") ?: return@delete call.error(HttpStatusCode.BadRequest, "invalid_request")
            call.changed(support.end(call.requester(principal), id))
        }
        get("/support/access/{id}/accounts") {
            val (principal, access) = call.grantedAccess() ?: return@get
            val found = accounts.findByOwner(access.customerId)
            call.viewed(principal, access, "accounts")
            call.respond(found.map { SupportAccountDto(it.id.toString(), maskIban(it.iban), it.name, money(it)) })
        }
        get("/support/access/{id}/accounts/{account}/payments") { call.payments() }
    }

    // Only the customer's own accounts. Anything else looks like no account at all.
    private suspend fun RoutingCall.payments() {
        val (principal, access) = grantedAccess() ?: return
        val accountId = uuid("account")
        val beforeText = request.queryParameters["before"]
        val before = beforeText?.let { HistoryCursor.decode(it) }
        val account = accounts.findByOwner(access.customerId).firstOrNull { it.id == accountId }
        val page = account?.let { history.history(access.customerId, it.iban, before, SUPPORT_PAGE) }
        when {
            accountId == null || (beforeText != null && before == null) ->
                error(HttpStatusCode.BadRequest, "invalid_request")
            account == null || page == null -> error(HttpStatusCode.NotFound, "account_not_found")
            else -> {
                viewed(principal, access, "payments", "account" to maskIban(account.iban))
                val dto = page.toDto()
                val masked = dto.payments.map {
                    it.copy(counterpartIban = maskIban(it.counterpartIban), message = null)
                }
                respond(dto.copy(payments = masked))
            }
        }
    }

    // The customer, in the bank's own app only. Saying yes needs a recent login, so a session someone left open
    // can't be used to let support in.
    fun customer(route: Route) = with(route) {
        get("/support-requests") {
            val principal = call.requireOwnApp() ?: return@get
            val now = Instant.now()
            call.respond(support.forCustomer(principal.subjectId(), LIST_SIZE).map { it.toDto(now) })
        }
        post("/support-requests/{id}/grant") {
            val principal = call.requireOwnApp() ?: return@post
            val id = call.uuid("id") ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_request")
            if (!call.requireRecentLogin(stepUp.maxAge)) return@post
            call.changed(support.answer(call.requester(principal), id, grant = true))
        }
        post("/support-requests/{id}/deny") {
            val principal = call.requireOwnApp() ?: return@post
            val id = call.uuid("id") ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_request")
            call.changed(support.answer(call.requester(principal), id, grant = false))
        }
        post("/support-requests/{id}/end") {
            val principal = call.requireOwnApp() ?: return@post
            val id = call.uuid("id") ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_request")
            call.changed(support.end(call.requester(principal), id))
        }
    }

    private suspend fun RoutingCall.requireStaff() = requireStaff(SUPPORT_ROLE)

    private suspend fun RoutingCall.requireOwnApp() = requireRoleFrom(CUSTOMER_ROLE, OWN_APP)

    // Asking for an access that isn't there, isn't yours or has run out is logged too: that is what someone
    // looking where they shouldn't would do.
    private suspend fun RoutingCall.grantedAccess(): Pair<JWTPrincipal, SupportAccess>? {
        val principal = requireStaff() ?: return null
        val id = uuid("id")
        val access = id?.let { support.granted(principal.subjectId(), it) }
        if (access == null) {
            val details = mapOf("access" to (id?.toString() ?: "invalid"), "reason" to "no_access")
            audit.record(AuditEvent(requester(principal), AuditActions.SUPPORT_DATA_VIEWED, Outcomes.REFUSED, details))
            error(HttpStatusCode.Forbidden, "no_access")
        }
        return access?.let { principal to it }
    }

    private suspend fun RoutingCall.viewed(
        principal: JWTPrincipal,
        access: SupportAccess,
        what: String,
        vararg more: Pair<String, String>,
    ) {
        val details = mapOf(
            CUSTOMER_DETAIL to access.customerId.toString(),
            "access" to access.id.toString(),
            "staff" to access.staffName,
            "what" to what,
        ) + more
        audit.record(AuditEvent(requester(principal), AuditActions.SUPPORT_DATA_VIEWED, Outcomes.DONE, details))
    }

    private suspend fun RoutingCall.changed(result: ChangeAccess) = when (result) {
        is ChangeAccess.Changed -> respond(result.access.toDto(Instant.now()))
        ChangeAccess.NotFound -> error(HttpStatusCode.NotFound, "request_not_found")
        ChangeAccess.NotOpen -> error(HttpStatusCode.Conflict, "request_not_open")
    }

    private fun RoutingCall.uuid(name: String): UUID? =
        parameters[name]?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    private fun money(account: no.nordicbank.account.Account) =
        MoneyDto(BigDecimal.valueOf(account.balanceMinor, 2).toPlainString(), account.currency)
}

/** Responds 403 and returns null unless the caller has [role] and the token came through [app]. */
internal suspend fun RoutingCall.requireRoleFrom(role: String, app: String): JWTPrincipal? {
    val principal = requireRole(role) ?: return null
    val fromApp = principal.clientId() == app
    if (!fromApp) error(HttpStatusCode.Forbidden, "access_denied")
    return principal.takeIf { fromApp }
}

// Staff: the role, through the support app, and a login with a one-time code. A stolen password alone isn't enough.
internal suspend fun RoutingCall.requireStaff(role: String): JWTPrincipal? {
    val principal = requireRoleFrom(role, SUPPORT_APP) ?: return null
    val mfa = principal.payload.getClaim("acr").asString() == MFA
    if (!mfa) error(HttpStatusCode.Forbidden, "mfa_required")
    return principal.takeIf { mfa }
}

// The name the customer sees in the request. From the token, so support can't pose as someone else.
private fun JWTPrincipal.staffName(): String {
    val name = payload.getClaim("name").asString() ?: payload.getClaim("preferred_username").asString()
    return (name?.takeIf { it.isNotBlank() } ?: "Kundestøtte").take(MAX_STAFF_NAME)
}
