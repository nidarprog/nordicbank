package no.nordicbank.portal.web

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import no.nordicbank.portal.bank.ServiceAnswer
import java.util.UUID

// For the support app's calls. Ids and cursors are checked here, so nothing else ends up in the path to
// account-service.

// The history cursor account-service hands out.
private val CURSOR = Regex("^[A-Za-z0-9_-]{1,200}$")

internal fun ApplicationCall.staffPaymentsPath(): String? {
    val id = uuidParameter("id")
    val account = uuidParameter("account")
    val before = request.queryParameters["before"]
    val valid = id != null && account != null && (before == null || CURSOR.matches(before))
    val path = "/support/access/$id/accounts/$account/payments" + before?.let { "?before=$it" }.orEmpty()
    return path.takeIf { valid }
}

// Only the parameters account-service knows, and only in the shapes it takes.
internal fun ApplicationCall.auditQuery(): String? {
    val params = request.queryParameters
    val person = params["person"]
    val before = params["before"]
    val ok = (person == null || uuidOrNull(person) != null) && (before == null || before.toLongOrNull() != null)
    val parts = listOfNotNull(person?.let { "person=$it" }, before?.let { "before=$it" })
    return if (!ok) null else parts.joinToString("&").let { if (it.isEmpty()) "" else "?$it" }
}

internal fun ApplicationCall.uuidParameter(name: String) = parameters[name]?.let { uuidOrNull(it) }

private fun uuidOrNull(text: String) = runCatching { UUID.fromString(text) }.getOrNull()

internal suspend fun ApplicationCall.badRequest() =
    respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_request"))

internal suspend fun ApplicationCall.relay(answer: ServiceAnswer) =
    respondText(answer.body, ContentType.Application.Json, HttpStatusCode.fromValue(answer.status))
