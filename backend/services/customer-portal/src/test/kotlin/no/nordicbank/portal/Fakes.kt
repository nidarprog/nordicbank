package no.nordicbank.portal

import kotlinx.serialization.json.Json
import no.nordicbank.portal.apps.ConnectedApp
import no.nordicbank.portal.apps.ConnectedApps
import no.nordicbank.portal.bank.BankApi
import no.nordicbank.portal.bank.LedgerAccount
import no.nordicbank.portal.bank.LimitRequest
import no.nordicbank.portal.bank.Money
import no.nordicbank.portal.bank.PayeeRequest
import no.nordicbank.portal.bank.PaymentAnswer
import no.nordicbank.portal.bank.PaymentRequest
import no.nordicbank.portal.bank.RateLimitedException
import no.nordicbank.portal.bank.ServiceAccount
import no.nordicbank.portal.bank.ServiceAnswer
import no.nordicbank.portal.bank.TokenRejectedException
import no.nordicbank.portal.oidc.AuthorizationRequest
import no.nordicbank.portal.oidc.IdClaims
import no.nordicbank.portal.oidc.IdentityProvider
import no.nordicbank.portal.oidc.OidcException
import no.nordicbank.portal.oidc.Pkce
import no.nordicbank.portal.oidc.Scopes
import no.nordicbank.portal.oidc.Tokens

const val ISSUER = "http://localhost:8443/realms/nordicbank"
const val KARI = "3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c01"

/** Stands in for Keycloak. Checks the parts a real one would: the code, the PKCE verifier and the nonce. */
class FakeIdentity : IdentityProvider {
    var lastRequest: AuthorizationRequest? = null
    var refreshFails = false

    // Pretends Keycloak let the customer back in on an old session even though max_age asked for a new login.
    var oldLogin = false
    var refreshes = 0
    val scopesAsked = mutableListOf<String>()
    val loggedOut = mutableListOf<String>()

    override suspend fun authorizationUrl(request: AuthorizationRequest): String {
        lastRequest = request
        return "$ISSUER/protocol/openid-connect/auth?client_id=customer-portal&request_uri=urn%3Atest"
    }

    override suspend fun exchangeCode(code: String, verifier: String): Tokens {
        if (code != "good-code") throw OidcException("unknown code")
        if (Pkce.challenge(verifier) != lastRequest?.codeChallenge) throw OidcException("PKCE verifier does not match")
        return Tokens("access-1", "refresh-1", "id-token", 300)
    }

    // Names each access token after the service it is for, like the audience Keycloak would put in it.
    override suspend fun refresh(refreshToken: String, scope: String): Tokens {
        if (refreshFails) throw OidcException("refresh token expired")
        refreshes++
        scopesAsked += scope
        val service = when (scope) {
            Scopes.ACCOUNT_SERVICE -> "account"
            Scopes.STAFF_LOGIN -> "staff"
            Scopes.LEDGER_SERVICE -> "ledger"
            Scopes.CONSENTS -> "apps"
            else -> throw OidcException("unexpected scope $scope")
        }
        return Tokens("$service-$refreshes", "refresh-$refreshes", null, 300)
    }

    override suspend fun logout(refreshToken: String) {
        loggedOut += refreshToken
    }

    override fun verifyIdToken(idToken: String, nonce: String, maxAge: Long?): IdClaims {
        if (nonce != lastRequest?.nonce) throw OidcException("nonce does not match")
        if (maxAge != null && oldLogin) throw OidcException("auth_time older than max_age")
        return IdClaims(KARI, "Kari Nordmann", 0)
    }
}

class FakeBank : BankApi {
    val tokensSeen = mutableListOf<String>()
    val ledgerTokensSeen = mutableListOf<String>()
    var rejectTokens = false
    val payments = mutableMapOf<String, PaymentRequest>()
    var needsNewLogin = false
    var rateLimited = false
    var limit = "10000.00"

    override suspend fun accounts(accessToken: String): List<ServiceAccount> {
        use(accessToken)
        return listOf(
            ServiceAccount("acc-1", "NO0300000000011", "Brukskonto", Money("24250.75", "NOK")),
            ServiceAccount("acc-2", "NO0300000000022", "Sparekonto", Money("150000.00", "NOK")),
        )
    }

    override suspend fun ledgerAccounts(accessToken: String): List<LedgerAccount> {
        ledgerTokensSeen += accessToken
        if (rejectTokens) throw TokenRejectedException("401")
        return listOf(LedgerAccount("acc-1", "NO0300000000011", Money("24250.75", "NOK")))
    }

    // Behaves like account-service: same key and body is a replay, same key with another body is refused.
    override suspend fun pay(accessToken: String, idempotencyKey: String, payment: PaymentRequest): PaymentAnswer {
        use(accessToken)
        if (rateLimited) throw RateLimitedException("/payments", "17")
        if (needsNewLogin) return PaymentAnswer(401, """{"error":"insufficient_user_authentication"}""", false)
        val earlier = payments.putIfAbsent(idempotencyKey, payment)
        return when {
            payment.amount == "999999.00" -> PaymentAnswer(422, """{"error":"insufficient_funds"}""", false)
            earlier == null -> PaymentAnswer(201, CREATED, false)
            earlier == payment -> PaymentAnswer(201, CREATED, true)
            else -> PaymentAnswer(422, """{"error":"idempotency_key_reused"}""", false)
        }
    }

    override suspend fun paymentLimit(accessToken: String): String {
        use(accessToken)
        return """{"limit":{"amount":"$limit","currency":"NOK"},""" +
            """"bankLimit":{"amount":"10000.00","currency":"NOK"}}"""
    }

    override suspend fun setPaymentLimit(accessToken: String, limit: LimitRequest): ServiceAnswer {
        use(accessToken)
        if (needsNewLogin) return ServiceAnswer(401, """{"error":"insufficient_user_authentication"}""")
        this.limit = limit.amount
        return ServiceAnswer(200, paymentLimit(accessToken))
    }

    // Kari has two accounts here. Any other account number is someone else's, as account-service would see it.
    val historyAsked = mutableListOf<Pair<String, String?>>()

    override suspend fun paymentHistory(accessToken: String, iban: String, before: String?): ServiceAnswer {
        use(accessToken)
        historyAsked += iban to before
        if (iban !in setOf("NO0300000000011", "NO0300000000022")) {
            return ServiceAnswer(404, """{"error":"account_not_found"}""")
        }
        return ServiceAnswer(200, """{"payments":[],"next":null}""")
    }

    override suspend fun activity(accessToken: String): ServiceAnswer {
        use(accessToken)
        return ServiceAnswer(200, ACTIVITY)
    }

    val payees = mutableListOf<PayeeRequest>()
    val removed = mutableListOf<String>()

    override suspend fun payees(accessToken: String): ServiceAnswer {
        use(accessToken)
        return ServiceAnswer(200, Json.encodeToString(payees))
    }

    override suspend fun addPayee(accessToken: String, payee: PayeeRequest): ServiceAnswer {
        use(accessToken)
        payees += payee
        return ServiceAnswer(201, Json.encodeToString(payee))
    }

    override suspend fun removePayee(accessToken: String, id: String): ServiceAnswer {
        use(accessToken)
        removed += id
        return ServiceAnswer(204, "")
    }

    val supportAnswers = mutableListOf<Pair<String, String>>()

    // What the support app sent on, as method, path and body.
    val staffCalls = mutableListOf<Triple<String, String, String?>>()

    override suspend fun staff(accessToken: String, method: String, path: String, json: String?): ServiceAnswer {
        use(accessToken)
        staffCalls += Triple(method, path, json)
        return ServiceAnswer(if (method == "POST") 201 else 200, "[]")
    }

    override suspend fun supportRequests(accessToken: String): ServiceAnswer {
        use(accessToken)
        return ServiceAnswer(200, "[]")
    }

    override suspend fun answerSupportRequest(accessToken: String, id: String, answer: String): ServiceAnswer {
        use(accessToken)
        supportAnswers += id to answer
        return ServiceAnswer(200, """{"id":"$id"}""")
    }

    private fun use(accessToken: String) {
        tokensSeen += accessToken
        if (rejectTokens) throw TokenRejectedException("401")
    }

    companion object {
        const val ACTIVITY = """[{"at":"2026-01-01T10:00:00Z","action":"payment","outcome":"done",""" +
            """"client":"customer-portal","details":{"amount":"100.00"}}]"""
        const val CREATED = """{"id":"p-1","status":"COMPLETED"}"""
    }
}

/** Stands in for Keycloak's account API: the apps the customer has let in. */
class FakeApps : ConnectedApps {
    val connected = mutableListOf(
        ConnectedApp(
            "fintech-simulator",
            "Fintech simulator",
            listOf("Make payments from your accounts", "See your accounts and payments"),
            "2026-12-07T10:00:00Z",
        ),
    )
    val tokensSeen = mutableListOf<String>()

    override suspend fun list(accessToken: String): List<ConnectedApp> {
        tokensSeen += accessToken
        return connected.toList()
    }

    override suspend fun revoke(accessToken: String, clientId: String): Boolean {
        tokensSeen += accessToken
        return connected.removeIf { it.clientId == clientId }
    }
}
