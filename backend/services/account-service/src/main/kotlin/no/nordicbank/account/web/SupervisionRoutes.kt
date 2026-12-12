package no.nordicbank.account.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.AuditEntry
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.AuditLog
import no.nordicbank.account.audit.Outcomes
import java.util.UUID

const val AUDITOR_ROLE = "auditor"

private const val DEFAULT_ENTRIES = 50
private const val MAX_ENTRIES = 200

/** An entry as supervision sees it: everything, hashes too, so they can check the chain themselves. */
@Serializable
data class AuditEntryDto(
    val id: Long,
    val at: String,
    val actor: String,
    val client: String,
    val requestId: String?,
    val action: String,
    val outcome: String,
    val details: Map<String, String>,
    val prevHash: String,
    val hash: String,
)

/** Whether the chain holds, and if not the first entry that doesn't fit. */
@Serializable
data class AuditCheckDto(val status: String, val entries: Long, val brokenAt: Long?)

private fun AuditEntry.toDto() = AuditEntryDto(
    id = id,
    at = occurredAt.toString(),
    actor = event.requester.id.toString(),
    client = event.requester.clientId,
    requestId = event.requester.requestId,
    action = event.action,
    outcome = event.outcome,
    details = event.details,
    prevHash = prevHash,
    hash = hash,
)

// Supervision reads the whole audit log: who did what, including everything customer support did. It sees
// payments as they are in the log, but not balances or the accounts themselves. Each read is logged as well, so
// supervision is watched too. Like support, only through the support app and with a one-time code at login.
fun Route.supervisionRoutes(audit: AuditLog) {
    get("/audit") {
        val principal = call.requireStaff(AUDITOR_ROLE) ?: return@get
        val params = call.request.queryParameters
        val person = params["person"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val before = params["before"]?.toLongOrNull()
        val limit = params["limit"]?.toIntOrNull()
        val valid = (params["person"] == null || person != null) &&
            (params["before"] == null || before != null) &&
            (params["limit"] == null || limit in 1..MAX_ENTRIES)
        if (!valid) return@get call.error(HttpStatusCode.BadRequest, "invalid_request")

        val read = listOfNotNull(person?.let { "person" to it.toString() }, before?.let { "before" to it.toString() })
        audit.record(AuditEvent(call.requester(principal), AuditActions.AUDIT_LOG_READ, Outcomes.DONE, read.toMap()))
        call.respond(audit.search(person, before, limit ?: DEFAULT_ENTRIES).map { it.toDto() })
    }
    get("/audit/check") {
        call.requireStaff(AUDITOR_ROLE) ?: return@get
        val check = audit.check()
        call.respond(AuditCheckDto(if (check.brokenAt == null) "OK" else "BROKEN", check.entries, check.brokenAt))
    }
}
