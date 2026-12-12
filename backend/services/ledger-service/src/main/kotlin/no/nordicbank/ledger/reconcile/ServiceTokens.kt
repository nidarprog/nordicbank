package no.nordicbank.ledger.reconcile

import kotlinx.coroutines.future.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import no.nordicbank.security.client.ClientKeys
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant

class ReconciliationException(message: String) : RuntimeException(message)

/**
 * The ledger's own token for account-service: client credentials, a signed client assertion instead of a
 * secret, and a DPoP proof so the token is bound to the ledger's key. Kept until shortly before it expires.
 */
class ServiceTokens(
    private val settings: ReconciliationSettings,
    private val keys: ClientKeys,
    private val http: HttpClient,
    private val clock: Clock = Clock.systemUTC(),
) {
    private var current: Pair<String, Instant>? = null

    suspend fun token(): String {
        current?.let { (token, until) -> if (clock.instant().isBefore(until)) return token }
        val fresh = fetch()
        current = fresh
        return fresh.first
    }

    fun forget() {
        current = null
    }

    private suspend fun fetch(): Pair<String, Instant> {
        val form = listOf(
            "grant_type" to "client_credentials",
            "client_id" to settings.clientId,
            "client_assertion_type" to "urn:ietf:params:oauth:client-assertion-type:jwt-bearer",
            "client_assertion" to keys.clientAssertion(settings.clientId, settings.issuer),
        ).joinToString("&") { "${it.first}=${URLEncoder.encode(it.second, Charsets.UTF_8)}" }
        val request = HttpRequest.newBuilder(URI(settings.tokenEndpoint))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("DPoP", keys.dpop.proof("POST", settings.tokenEndpoint))
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build()
        val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        val refused = ReconciliationException("token request answered ${response.statusCode()}")
        val body = runCatching { Json.parseToJsonElement(response.body()).jsonObject }.getOrNull() ?: throw refused
        val token = body["access_token"]?.jsonPrimitive?.content
        // A plain Bearer token here would mean the DPoP binding silently didn't happen.
        val bound = body["token_type"]?.jsonPrimitive?.content == "DPoP"
        if (response.statusCode() != HTTP_OK || token == null || !bound) throw refused
        val lifetime = body["expires_in"]?.jsonPrimitive?.longOrNull ?: 0
        return token to clock.instant().plusSeconds(lifetime - MARGIN_SECONDS)
    }

    private companion object {
        const val HTTP_OK = 200
        const val MARGIN_SECONDS = 30L
    }
}
