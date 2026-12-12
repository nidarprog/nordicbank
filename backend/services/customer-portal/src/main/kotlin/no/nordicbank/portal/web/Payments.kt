package no.nordicbank.portal.web

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import no.nordicbank.portal.apps.ConnectedApps
import no.nordicbank.portal.bank.BankApi
import no.nordicbank.portal.bank.LimitRequest
import no.nordicbank.portal.bank.PayeeRequest
import no.nordicbank.portal.bank.PaymentRequest
import no.nordicbank.portal.session.Session

const val IDEMPOTENCY_KEY = "Idempotency-Key"
private val idempotencyKeyPattern = Regex("^[A-Za-z0-9-]{16,64}$")
private val ibanPattern = Regex("^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$")
private val cursorPattern = Regex("^[A-Za-z0-9_-]{1,200}$")
private val clientIdPattern = Regex("^[A-Za-z0-9_-]{1,100}$")
private val uuidPattern = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

/**
 * Passes a payment from the page on to account-service with the session's token. The page makes the
 * Idempotency-Key once per payment and sends the same one if it has to try again, so a retry after a timeout
 * can't pay twice. Only known fields are read from the body, and it is sent on as new JSON, not as received.
 */
suspend fun ApplicationCall.pay(bank: BankApi, session: Session) {
    val key = request.headers[IDEMPOTENCY_KEY]
    val payment = strict<PaymentRequest>(receiveText())
    if (key == null || !idempotencyKeyPattern.matches(key) || payment == null) {
        respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_request"))
        return
    }
    val answer = bank.pay(session.accountToken, key, payment)
    if (answer.replayed) response.header("Idempotent-Replayed", "true")
    respondText(answer.body, ContentType.Application.Json, HttpStatusCode.fromValue(answer.status))
}

/** Passes a new payment limit on to account-service. Raising it may need a new login, like a large payment. */
suspend fun ApplicationCall.setPaymentLimit(bank: BankApi, session: Session) {
    val limit = strict<LimitRequest>(receiveText())
    if (limit == null) {
        respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_request"))
        return
    }
    val answer = bank.setPaymentLimit(session.accountToken, limit)
    respondText(answer.body, ContentType.Application.Json, HttpStatusCode.fromValue(answer.status))
}

/**
 * One page of an account's history. The account number and cursor go into account-service's URL, so they are
 * checked here first: nothing from the page can change the path or add other parameters.
 */
suspend fun ApplicationCall.paymentHistory(bank: BankApi, session: Session) {
    val iban = parameters["iban"].orEmpty()
    val before = request.queryParameters["before"]
    if (!ibanPattern.matches(iban) || (before != null && !cursorPattern.matches(before))) {
        respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_request"))
        return
    }
    val answer = bank.paymentHistory(session.accountToken, iban, before)
    respondText(answer.body, ContentType.Application.Json, HttpStatusCode.fromValue(answer.status))
}

/** Saves a payee. account-service checks the name and account number, the portal only the shape. */
suspend fun ApplicationCall.addPayee(bank: BankApi, session: Session) {
    val payee = strict<PayeeRequest>(receiveText())
    if (payee == null) {
        respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_request"))
        return
    }
    val answer = bank.addPayee(session.accountToken, payee)
    respondText(answer.body, ContentType.Application.Json, HttpStatusCode.fromValue(answer.status))
}

/** The id goes into account-service's URL, so only an id that looks like one gets that far. */
suspend fun ApplicationCall.removePayee(bank: BankApi, session: Session) {
    val id = parameters["id"].orEmpty()
    if (!uuidPattern.matches(id)) {
        respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_request"))
        return
    }
    val answer = bank.removePayee(session.accountToken, id)
    if (answer.status == HttpStatusCode.NoContent.value) {
        respond(HttpStatusCode.NoContent)
    } else {
        respondText(answer.body, ContentType.Application.Json, HttpStatusCode.fromValue(answer.status))
    }
}

/** Withdraws the customer's consent to an app. The client id goes into Keycloak's URL, so it is checked first. */
suspend fun ApplicationCall.revokeApp(apps: ConnectedApps, session: Session) {
    val clientId = parameters["clientId"].orEmpty()
    if (!clientIdPattern.matches(clientId)) {
        respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_request"))
        return
    }
    if (apps.revoke(session.appsToken, clientId)) {
        respond(HttpStatusCode.NoContent)
    } else {
        respond(HttpStatusCode.NotFound, mapOf("error" to "app_not_found"))
    }
}

// Only the known fields, nothing else. Anything that doesn't fit gives null.
private inline fun <reified T> strict(text: String): T? = try {
    Json.decodeFromString<T>(text)
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private val supportAnswers = setOf("grant", "deny", "end")

/**
 * The customer's answer to customer support. Saying yes may need a new login first, like a large payment. The
 * id and the answer go into account-service's URL, so only ones that look right get that far.
 */
suspend fun ApplicationCall.answerSupportRequest(bank: BankApi, session: Session) {
    val id = parameters["id"].orEmpty()
    val answer = parameters["answer"].orEmpty()
    if (!uuidPattern.matches(id) || answer !in supportAnswers) {
        respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_request"))
        return
    }
    val result = bank.answerSupportRequest(session.accountToken, id, answer)
    respondText(result.body, ContentType.Application.Json, HttpStatusCode.fromValue(result.status))
}
