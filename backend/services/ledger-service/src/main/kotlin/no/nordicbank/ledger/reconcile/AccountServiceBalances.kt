package no.nordicbank.ledger.reconcile

import kotlinx.coroutines.future.await
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import no.nordicbank.ledger.MoneyDto
import no.nordicbank.security.dpop.DpopKey
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID

@Serializable
private data class BalanceDto(val accountId: String, val iban: String, val balance: MoneyDto)

/** Reads every balance from account-service's internal endpoint with the ledger's own token. */
class AccountServiceBalances(
    private val settings: ReconciliationSettings,
    private val tokens: ServiceTokens,
    private val dpop: DpopKey,
    private val http: HttpClient,
) : BalanceSource {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun balances(): List<BankBalance> {
        val token = tokens.token()
        val request = HttpRequest.newBuilder(URI(settings.accountServiceUrl + PATH))
            .header("Authorization", "DPoP $token")
            .header("DPoP", dpop.proof("GET", settings.accountServicePublicUrl + PATH, token))
            .GET()
            .build()
        val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        if (response.statusCode() == HTTP_UNAUTHORIZED) tokens.forget()
        if (response.statusCode() != HTTP_OK) throw ReconciliationException("$PATH answered ${response.statusCode()}")
        return json.decodeFromString<List<BalanceDto>>(response.body()).map {
            val minor = BigDecimal(it.balance.amount).movePointRight(2).longValueExact()
            BankBalance(UUID.fromString(it.accountId), it.iban, minor)
        }
    }

    private companion object {
        const val PATH = "/internal/balances"
        const val HTTP_OK = 200
        const val HTTP_UNAUTHORIZED = 401
    }
}
