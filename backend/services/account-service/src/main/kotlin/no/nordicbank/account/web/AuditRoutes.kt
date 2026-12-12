package no.nordicbank.account.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.log
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.plugins.callid.callId
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import no.nordicbank.account.audit.AuditLog
import no.nordicbank.account.audit.Requester
import no.nordicbank.account.audit.toActivityDto
import no.nordicbank.account.payment.UNKNOWN_CLIENT
import no.nordicbank.security.requireRole
import no.nordicbank.security.subjectId

/** The bank's own app. Only it may show the customer their activity log. */
const val OWN_APP = "customer-portal"
private const val ACTIVITY_PAGE = 50

fun ApplicationCall.requester(principal: JWTPrincipal) = Requester(principal.subjectId(), principal.clientId(), callId)

internal fun JWTPrincipal.clientId(): String = payload.getClaim("azp").asString() ?: UNKNOWN_CLIENT

@Serializable
data class AuditStatusDto(val status: String, val entries: Long)

// The customer's own entries, newest first. A fintech with read access to the accounts doesn't get this: it
// would show what the customer did in the bank's app and through other clients.
fun Route.activityRoutes(audit: AuditLog) {
    get("/activity") {
        val principal = call.requireRole(CUSTOMER_ROLE) ?: return@get
        if (principal.clientId() != OWN_APP) return@get call.error(HttpStatusCode.Forbidden, "access_denied")
        call.respond(audit.activityOf(principal.subjectId(), ACTIVITY_PAGE).map { it.toActivityDto() })
    }
}

// Whether the chain holds, and how long it is. Which entry broke is only in the log.
fun Route.auditHealthRoutes(audit: AuditLog) {
    get("/health/audit") {
        val check = audit.check()
        if (check.brokenAt != null) call.application.log.error("Audit chain broken at entry {}", check.brokenAt)
        val status = if (check.brokenAt == null) "OK" else "BROKEN"
        call.respond(AuditStatusDto(status, check.entries))
    }
}
