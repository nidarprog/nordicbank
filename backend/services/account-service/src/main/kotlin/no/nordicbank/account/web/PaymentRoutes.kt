package no.nordicbank.account.web

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.post
import no.nordicbank.account.StepUpSettings
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.AuditLog
import no.nordicbank.account.audit.Outcomes
import no.nordicbank.account.limit.PaymentLimit
import no.nordicbank.account.limit.PaymentLimitRepository
import no.nordicbank.account.limit.minorToText
import no.nordicbank.account.payment.PaymentRepository
import no.nordicbank.account.payment.PaymentRequestDto
import no.nordicbank.account.payment.PaymentResult
import no.nordicbank.account.payment.toCommand
import no.nordicbank.account.payment.toDto
import no.nordicbank.security.requireRecentLogin
import no.nordicbank.security.requireRole
import no.nordicbank.security.requireScope
import no.nordicbank.security.subjectId
import no.nordicbank.service.Metrics

const val PAYMENTS_SCOPE = "payments"
const val IDEMPOTENCY_KEY = "Idempotency-Key"
private val idempotencyKeyPattern = Regex("^[A-Za-z0-9-]{16,64}$")

// Customer role says who the user is. The payments scope says the customer let this client pay for them.
// Payments above the customer's limit also need a recent login, so a session left open (or a stolen refresh
// token) can't empty the account without the customer logging in again.
fun Route.paymentRoutes(
    payments: PaymentRepository,
    limits: PaymentLimitRepository,
    audit: AuditLog,
    stepUp: StepUpSettings,
) {
    post("/payments") {
        val principal = call.requireRole(CUSTOMER_ROLE) ?: return@post
        call.requireScope(PAYMENTS_SCOPE) ?: return@post

        val key = call.request.headers[IDEMPOTENCY_KEY]
        if (key == null || !idempotencyKeyPattern.matches(key)) {
            return@post call.error(HttpStatusCode.BadRequest, "invalid_idempotency_key")
        }
        val request = runCatching { call.receive<PaymentRequestDto>() }.getOrNull()
        val requester = call.requester(principal)
        val command = request?.toCommand(principal.subjectId(), key)
            ?.copy(clientId = requester.clientId, requestId = requester.requestId)
            ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_request")
        val limit = PaymentLimit.of(limits.find(command.ownerId), stepUp.thresholdMinor)
        if (command.amountMinor > limit.limitMinor && !call.requireRecentLogin(stepUp.maxAge)) {
            val details = mapOf(
                "from" to command.fromIban,
                "to" to command.toIban,
                "amount" to minorToText(command.amountMinor),
                "currency" to command.currency,
            )
            audit.record(AuditEvent(requester, AuditActions.PAYMENT, Outcomes.NEEDS_LOGIN, details))
            countPayment(Outcomes.NEEDS_LOGIN)
            return@post
        }

        when (val result = payments.pay(command)) {
            is PaymentResult.Created -> {
                countPayment(Outcomes.DONE)
                call.response.header(HttpHeaders.Location, "/payments/${result.payment.id}")
                call.respond(HttpStatusCode.Created, result.payment.toDto())
            }
            is PaymentResult.Replayed -> {
                countPayment("replayed")
                call.response.header("Idempotent-Replayed", "true")
                call.response.header(HttpHeaders.Location, "/payments/${result.payment.id}")
                call.respond(HttpStatusCode.Created, result.payment.toDto())
            }
            is PaymentResult.AccountNotFound -> {
                countPayment(Outcomes.REFUSED, result.error)
                call.error(HttpStatusCode.NotFound, result.error)
            }
            is PaymentResult.Rejected -> {
                countPayment(Outcomes.REFUSED, result.error)
                call.error(HttpStatusCode.UnprocessableEntity, result.error)
            }
        }
    }
}

// reason is one of the service's own error codes, so the number of series stays small.
private fun countPayment(outcome: String, reason: String = "") =
    Metrics.count("nordicbank.payments", "Payments by outcome", "outcome" to outcome, "reason" to reason)

internal suspend fun RoutingCall.error(status: HttpStatusCode, code: String) =
    respondText("""{"error":"$code"}""", ContentType.Application.Json, status)
