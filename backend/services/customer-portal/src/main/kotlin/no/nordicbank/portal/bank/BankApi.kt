package no.nordicbank.portal.bank

import kotlinx.coroutines.future.await
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import no.nordicbank.portal.ServiceUrl
import no.nordicbank.security.dpop.DpopKey
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

@Serializable
data class Money(val amount: String, val currency: String)

@Serializable
data class ServiceAccount(val id: String, val iban: String, val name: String, val balance: Money)

@Serializable
data class LedgerAccount(val accountId: String, val iban: String, val balance: Money)

@Serializable
data class PaymentRequest(
    val fromIban: String,
    val toIban: String,
    val amount: String,
    val currency: String,
    val message: String? = null,
)

@Serializable
data class LimitRequest(val amount: String)

@Serializable
data class PayeeRequest(val name: String, val iban: String)

/** account-service's answer, passed on to the page as it is. */
data class ServiceAnswer(val status: Int, val body: String)

/** account-service's answer to a payment. The page gets it as it is, so it can show why a payment failed. */
data class PaymentAnswer(val status: Int, val body: String, val replayed: Boolean)

/** The service turned the token down. The portal ends the session. */
class TokenRejectedException(message: String) : RuntimeException(message)

class ServiceException(message: String) : RuntimeException(message)

/** The service says this customer sends too many requests. [retryAfter] is its Retry-After, in seconds. */
class RateLimitedException(path: String, val retryAfter: String) : RuntimeException("$path answered 429")

// One function for each call the page can make, like BankClient.
@Suppress("TooManyFunctions")
interface BankApi {
    suspend fun accounts(accessToken: String): List<ServiceAccount>

    suspend fun ledgerAccounts(accessToken: String): List<LedgerAccount>

    suspend fun pay(accessToken: String, idempotencyKey: String, payment: PaymentRequest): PaymentAnswer

    /** The customer's limit for payments without a new login, as account-service's JSON. */
    suspend fun paymentLimit(accessToken: String): String

    suspend fun setPaymentLimit(accessToken: String, limit: LimitRequest): ServiceAnswer

    /** One page of an account's payments, newest first. [before] is the cursor from the page before. */
    suspend fun paymentHistory(accessToken: String, iban: String, before: String?): ServiceAnswer

    /** The customer's own audit entries, newest first, as account-service's JSON. */
    suspend fun activity(accessToken: String): ServiceAnswer

    /** The customer's saved payees, as account-service's JSON. */
    suspend fun payees(accessToken: String): ServiceAnswer

    suspend fun addPayee(accessToken: String, payee: PayeeRequest): ServiceAnswer

    /** [id] is checked by the caller, since it goes into the path. */
    suspend fun removePayee(accessToken: String, id: String): ServiceAnswer

    /** Requests from customer support to see the accounts, newest first, as account-service's JSON. */
    suspend fun supportRequests(accessToken: String): ServiceAnswer

    /** [id] and [answer] (grant, deny or end) are checked by the caller, since they go into the path. */
    suspend fun answerSupportRequest(accessToken: String, id: String, answer: String): ServiceAnswer

    /** For the support app: [path] on account-service as staff, the answer passed on to the page as it is. */
    suspend fun staff(accessToken: String, method: String, path: String, json: String? = null): ServiceAnswer
}

/** Calls account-service and ledger-service like any other client: DPoP-bound token plus a fresh proof. */
// One function for each call the page can make, so it grows with the page.
@Suppress("TooManyFunctions")
class BankClient(
    private val accountService: ServiceUrl,
    private val ledgerService: ServiceUrl,
    private val dpop: DpopKey,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build(),
) : BankApi {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun accounts(accessToken: String): List<ServiceAccount> =
        json.decodeFromString(read(accountService, "/accounts", accessToken))

    override suspend fun ledgerAccounts(accessToken: String): List<LedgerAccount> =
        json.decodeFromString(read(ledgerService, "/ledger/accounts", accessToken))

    override suspend fun pay(accessToken: String, idempotencyKey: String, payment: PaymentRequest): PaymentAnswer {
        val write = Write("POST", Json.encodeToString(payment), idempotencyKey)
        val response = send(accountService, "/payments", accessToken, write)
        checkAnswer("/payments", response, PAYMENT_ANSWERS)
        return PaymentAnswer(
            response.statusCode(),
            response.body(),
            response.headers().firstValue("Idempotent-Replayed").orElse("") == "true",
        )
    }

    override suspend fun paymentLimit(accessToken: String): String = read(accountService, "/payment-limit", accessToken)

    override suspend fun setPaymentLimit(accessToken: String, limit: LimitRequest): ServiceAnswer {
        val response = send(accountService, "/payment-limit", accessToken, Write("PUT", Json.encodeToString(limit)))
        checkAnswer("/payment-limit", response, LIMIT_ANSWERS)
        return ServiceAnswer(response.statusCode(), response.body())
    }

    override suspend fun paymentHistory(accessToken: String, iban: String, before: String?): ServiceAnswer {
        val path = "/accounts/$iban/payments" + before?.let { "?before=$it" }.orEmpty()
        val response = send(accountService, path, accessToken)
        checkAnswer("/accounts/{iban}/payments", response, HISTORY_ANSWERS)
        return ServiceAnswer(response.statusCode(), response.body())
    }

    override suspend fun activity(accessToken: String): ServiceAnswer {
        val response = send(accountService, "/activity", accessToken)
        checkAnswer("/activity", response, ACTIVITY_ANSWERS)
        return ServiceAnswer(response.statusCode(), response.body())
    }

    override suspend fun payees(accessToken: String): ServiceAnswer {
        val response = send(accountService, "/payees", accessToken)
        checkAnswer("/payees", response, setOf(HTTP_OK))
        return ServiceAnswer(response.statusCode(), response.body())
    }

    override suspend fun addPayee(accessToken: String, payee: PayeeRequest): ServiceAnswer {
        val response = send(accountService, "/payees", accessToken, Write("POST", Json.encodeToString(payee)))
        checkAnswer("/payees", response, ADD_PAYEE_ANSWERS)
        return ServiceAnswer(response.statusCode(), response.body())
    }

    override suspend fun removePayee(accessToken: String, id: String): ServiceAnswer {
        val response = send(accountService, "/payees/$id", accessToken, Write("DELETE", ""))
        checkAnswer("/payees/{id}", response, REMOVE_PAYEE_ANSWERS)
        return ServiceAnswer(response.statusCode(), response.body())
    }

    override suspend fun supportRequests(accessToken: String): ServiceAnswer {
        val response = send(accountService, "/support-requests", accessToken)
        checkAnswer("/support-requests", response, setOf(HTTP_OK))
        return ServiceAnswer(response.statusCode(), response.body())
    }

    override suspend fun answerSupportRequest(accessToken: String, id: String, answer: String): ServiceAnswer {
        val response = send(accountService, "/support-requests/$id/$answer", accessToken, Write("POST", ""))
        checkAnswer("/support-requests/{id}/{answer}", response, SUPPORT_ANSWERS)
        return ServiceAnswer(response.statusCode(), response.body())
    }

    override suspend fun staff(accessToken: String, method: String, path: String, json: String?): ServiceAnswer {
        val write = if (method == "GET") null else Write(method, json.orEmpty())
        val response = send(accountService, path, accessToken, write)
        checkAnswer(path.substringBefore('?'), response, STAFF_ANSWERS)
        return ServiceAnswer(response.statusCode(), response.body())
    }

    // Throws unless the answer is one the page should get as it is.
    private fun checkAnswer(path: String, response: HttpResponse<String>, answers: Set<Int>) {
        val status = response.statusCode()
        // RFC 9470: the token is fine, but the login is too old for this. The page asks for a new one.
        val needsNewLogin = status == HTTP_UNAUTHORIZED && STEP_UP_ERROR in response.body()
        if (!needsNewLogin && status !in answers) throw failure(path, response)
    }

    private suspend fun read(service: ServiceUrl, path: String, accessToken: String): String {
        val response = send(service, path, accessToken)
        if (response.statusCode() != HTTP_OK) throw failure(path, response)
        return response.body()
    }

    private fun failure(path: String, response: HttpResponse<String>): RuntimeException =
        when (val status = response.statusCode()) {
            HTTP_UNAUTHORIZED -> TokenRejectedException("$path answered 401")
            HTTP_TOO_MANY_REQUESTS ->
                RateLimitedException(path, response.headers().firstValue("Retry-After").orElse("60"))
            else -> ServiceException("$path answered $status")
        }

    private suspend fun send(
        service: ServiceUrl,
        path: String,
        accessToken: String,
        write: Write? = null,
    ): HttpResponse<String> {
        val method = write?.method ?: "GET"
        val request = HttpRequest.newBuilder(URI(service.url + path))
            .timeout(REQUEST_TIMEOUT)
            .header("Authorization", "DPoP $accessToken")
            .header("DPoP", dpop.proof(method, service.publicUrl + path.substringBefore('?'), accessToken))
            .apply {
                if (write == null) {
                    GET()
                } else {
                    write.idempotencyKey?.let { header("Idempotency-Key", it) }
                    header("Content-Type", "application/json")
                    method(write.method, HttpRequest.BodyPublishers.ofString(write.json))
                }
            }
            .build()
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
    }

    private class Write(val method: String, val json: String, val idempotencyKey: String? = null)

    private companion object {
        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)
        val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(10)
        const val HTTP_OK = 200
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_TOO_MANY_REQUESTS = 429
        const val STEP_UP_ERROR = "insufficient_user_authentication"

        // Created (also for a replay), bad request, missing scope, unknown account, refused payment.
        val PAYMENT_ANSWERS = setOf(201, 400, 403, 404, 422)

        // Saved, bad request, missing scope, above the bank's limit.
        val LIMIT_ANSWERS = setOf(200, 400, 403, 422)

        // A page, bad request, not the customer's account.
        val HISTORY_ANSWERS = setOf(200, 400, 404)

        // The entries, or a client other than the portal.
        val ACTIVITY_ANSWERS = setOf(200, 403)

        // Saved, bad request, missing scope, saved already, too many.
        val ADD_PAYEE_ANSWERS = setOf(201, 400, 403, 409, 422)

        // Removed, bad request, missing scope, not the customer's.
        val REMOVE_PAYEE_ANSWERS = setOf(204, 400, 403, 404)

        // Answered, bad request, not the customer's, already answered or run out.
        val SUPPORT_ANSWERS = setOf(200, 400, 404, 409)

        // Staff: done, made, ended, bad request, no access or no one-time code, not found, open already, not possible.
        val STAFF_ANSWERS = setOf(200, 201, 204, 400, 403, 404, 409, 422)
    }
}
