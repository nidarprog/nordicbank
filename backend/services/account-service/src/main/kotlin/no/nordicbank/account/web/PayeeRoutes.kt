package no.nordicbank.account.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import no.nordicbank.account.payee.AddPayee
import no.nordicbank.account.payee.PayeeRepository
import no.nordicbank.account.payee.PayeeRequestDto
import no.nordicbank.account.payee.toDto
import no.nordicbank.account.payee.validName
import no.nordicbank.security.requireRole
import no.nordicbank.security.requireScope
import no.nordicbank.security.subjectId
import java.util.UUID

// The customer's saved payees. Reading needs the customer role, changing them the payments scope too, like
// paying. Someone else's payee answers 404, the same as one that doesn't exist.
fun Route.payeeRoutes(payees: PayeeRepository) {
    get("/payees") {
        val owner = call.requireRole(CUSTOMER_ROLE)?.subjectId() ?: return@get
        call.respond(payees.list(owner).map { it.toDto() })
    }
    post("/payees") {
        val principal = call.requireRole(CUSTOMER_ROLE) ?: return@post
        call.requireScope(PAYMENTS_SCOPE) ?: return@post
        val request = runCatching { call.receive<PayeeRequestDto>() }.getOrNull()
        val name = request?.validName() ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_request")
        when (val result = payees.add(call.requester(principal), name, request.iban)) {
            is AddPayee.Added -> call.respond(HttpStatusCode.Created, result.payee.toDto())
            AddPayee.AlreadySaved -> call.error(HttpStatusCode.Conflict, "payee_exists")
            AddPayee.Full -> call.error(HttpStatusCode.UnprocessableEntity, "too_many_payees")
        }
    }
    delete("/payees/{id}") {
        val principal = call.requireRole(CUSTOMER_ROLE) ?: return@delete
        call.requireScope(PAYMENTS_SCOPE) ?: return@delete
        val id = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: return@delete call.error(HttpStatusCode.BadRequest, "invalid_request")
        if (payees.remove(call.requester(principal), id)) {
            call.respond(HttpStatusCode.NoContent)
        } else {
            call.error(HttpStatusCode.NotFound, "payee_not_found")
        }
    }
}
