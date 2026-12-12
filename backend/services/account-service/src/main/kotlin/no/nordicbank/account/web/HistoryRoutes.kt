package no.nordicbank.account.web

import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import no.nordicbank.account.payment.HistoryCursor
import no.nordicbank.account.payment.PaymentHistoryRepository
import no.nordicbank.account.payment.isIban
import no.nordicbank.account.payment.toDto
import no.nordicbank.security.requireRole
import no.nordicbank.security.subjectId

private const val DEFAULT_PAGE = 20
private const val MAX_PAGE = 100

private class HistoryQuery(val before: HistoryCursor?, val limit: Int)

// Null when limit or before is there but isn't valid.
private fun historyQuery(params: Parameters): HistoryQuery? {
    val limitText = params["limit"]
    val beforeText = params["before"]
    val limit = limitText?.toIntOrNull()?.takeIf { it in 1..MAX_PAGE }
    val before = beforeText?.let { HistoryCursor.decode(it) }
    val valid = (limitText == null || limit != null) && (beforeText == null || before != null)
    return if (valid) HistoryQuery(before, limit ?: DEFAULT_PAGE) else null
}

// Payments to and from one of the customer's own accounts, newest first. Reading needs only the customer
// role, no payments scope and no recent login. Someone else's account answers 404 like one that doesn't
// exist, so guessing account numbers tells nobody anything.
fun Route.historyRoutes(history: PaymentHistoryRepository) {
    get("/accounts/{iban}/payments") {
        val owner = call.requireRole(CUSTOMER_ROLE)?.subjectId() ?: return@get
        val iban = call.parameters["iban"].orEmpty()
        val query = historyQuery(call.request.queryParameters)
        if (!isIban(iban) || query == null) return@get call.error(HttpStatusCode.BadRequest, "invalid_request")

        val page = history.history(owner, iban, query.before, query.limit)
            ?: return@get call.error(HttpStatusCode.NotFound, "account_not_found")
        call.respond(page.toDto())
    }
}
