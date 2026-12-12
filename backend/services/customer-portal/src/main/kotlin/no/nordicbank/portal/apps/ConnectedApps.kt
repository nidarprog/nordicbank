package no.nordicbank.portal.apps

import kotlinx.coroutines.future.await
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import no.nordicbank.portal.bank.ServiceException
import no.nordicbank.security.dpop.DpopKey
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

/**
 * An app the customer has let in. [scopes] are the texts from Keycloak's consent screen, which is what the account
 * API gives back instead of the scope names.
 */
@Serializable
data class ConnectedApp(val clientId: String, val name: String, val scopes: List<String>, val grantedAt: String?)

interface ConnectedApps {
    suspend fun list(accessToken: String): List<ConnectedApp>

    /** False if the customer had not let that app in. [clientId] is checked by the caller. */
    suspend fun revoke(accessToken: String, clientId: String): Boolean
}

/**
 * Keycloak keeps the consents, and its account API lets the customer see and withdraw their own. The portal
 * calls it with a token that is only for that API and only has the roles for consents, so it can't change
 * anything else about the customer, and nothing about anyone else.
 */
class KeycloakApps(
    private val applicationsUrl: String,
    private val dpop: DpopKey,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(TIMEOUT).build(),
) : ConnectedApps {
    override suspend fun list(accessToken: String): List<ConnectedApp> {
        val response = send("GET", applicationsUrl, accessToken)
        if (response.statusCode() != HTTP_OK) throw failure(response)
        return Json.parseToJsonElement(response.body()).jsonArray
            .map { it.jsonObject }
            .mapNotNull { app -> app["consent"]?.let { it as? JsonObject }?.let { app.toConnectedApp(it) } }
    }

    override suspend fun revoke(accessToken: String, clientId: String): Boolean {
        val response = send("DELETE", "$applicationsUrl/$clientId/consent", accessToken)
        return when (response.statusCode()) {
            HTTP_NO_CONTENT -> true
            HTTP_NOT_FOUND -> false
            else -> throw failure(response)
        }
    }

    private fun JsonObject.toConnectedApp(consent: JsonObject): ConnectedApp {
        val clientId = text("clientId").orEmpty()
        val scopes = consent["grantedScopes"]?.jsonArray.orEmpty().mapNotNull { it.jsonObject.text("name") }
        val granted = consent["createdDate"]?.jsonPrimitive?.longOrNull?.let { Instant.ofEpochMilli(it).toString() }
        return ConnectedApp(clientId, text("clientName")?.takeIf { it.isNotBlank() } ?: clientId, scopes, granted)
    }

    private fun JsonObject.text(name: String) = get(name)?.jsonPrimitive?.content

    private suspend fun send(method: String, url: String, accessToken: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI(url))
            .timeout(TIMEOUT)
            .header("Authorization", "DPoP $accessToken")
            .header("DPoP", dpop.proof(method, url, accessToken))
            .header("Accept", "application/json")
            .method(method, HttpRequest.BodyPublishers.noBody())
            .build()
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
    }

    // Keycloak's answer goes to the log only. The page just hears that it didn't work.
    private fun failure(response: HttpResponse<String>) =
        ServiceException("account API answered ${response.statusCode()} ${response.body().take(MAX_LOGGED_BODY)}")

    private companion object {
        val TIMEOUT: Duration = Duration.ofSeconds(10)
        const val HTTP_OK = 200
        const val HTTP_NO_CONTENT = 204
        const val HTTP_NOT_FOUND = 404
        const val MAX_LOGGED_BODY = 200
    }
}
