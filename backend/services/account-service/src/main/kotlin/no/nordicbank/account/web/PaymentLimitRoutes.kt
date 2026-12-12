package no.nordicbank.account.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import no.nordicbank.account.StepUpSettings
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.AuditLog
import no.nordicbank.account.audit.Outcomes
import no.nordicbank.account.limit.PaymentLimit
import no.nordicbank.account.limit.PaymentLimitRepository
import no.nordicbank.account.limit.PaymentLimitRequestDto
import no.nordicbank.account.limit.limitMinor
import no.nordicbank.account.limit.minorToText
import no.nordicbank.account.limit.toDto
import no.nordicbank.security.requireRecentLogin
import no.nordicbank.security.requireRole
import no.nordicbank.security.requireScope
import no.nordicbank.security.subjectId

// The customer can lower the limit for payments without a new login whenever they like. Raising it is the
// first thing someone at a session left open would do, so that needs a recent login, like a large payment.
// It can never go above the bank's limit.
fun Route.paymentLimitRoutes(limits: PaymentLimitRepository, audit: AuditLog, stepUp: StepUpSettings) {
    get("/payment-limit") {
        val owner = call.requireRole(CUSTOMER_ROLE)?.subjectId() ?: return@get
        call.respond(PaymentLimit.of(limits.find(owner), stepUp.thresholdMinor).toDto())
    }
    put("/payment-limit") {
        val principal = call.requireRole(CUSTOMER_ROLE) ?: return@put
        call.requireScope(PAYMENTS_SCOPE) ?: return@put
        val requester = call.requester(principal)
        val owner = requester.id

        val request = runCatching { call.receive<PaymentLimitRequestDto>() }.getOrNull()
        val wanted = request?.let { limitMinor(it.amount) }
            ?: return@put call.error(HttpStatusCode.BadRequest, "invalid_request")
        val details = mapOf("limit" to minorToText(wanted))
        if (wanted > stepUp.thresholdMinor) {
            val refused = details + ("reason" to "above_bank_limit")
            audit.record(AuditEvent(requester, AuditActions.PAYMENT_LIMIT, Outcomes.REFUSED, refused))
            return@put call.error(HttpStatusCode.UnprocessableEntity, "above_bank_limit")
        }
        val current = PaymentLimit.of(limits.find(owner), stepUp.thresholdMinor)
        if (wanted > current.limitMinor && !call.requireRecentLogin(stepUp.maxAge)) {
            audit.record(AuditEvent(requester, AuditActions.PAYMENT_LIMIT, Outcomes.NEEDS_LOGIN, details))
            return@put
        }

        limits.save(requester, wanted)
        call.respond(PaymentLimit.of(wanted, stepUp.thresholdMinor).toDto())
    }
}
