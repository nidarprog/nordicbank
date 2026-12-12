package no.nordicbank.portal.oidc

import kotlinx.coroutines.future.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import no.nordicbank.portal.OidcSettings
import no.nordicbank.security.client.ClientKeys
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

class OidcException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

data class Tokens(val accessToken: String, val refreshToken: String, val idToken: String?, val expiresInSeconds: Long)

/** [maxAge] in seconds. When set, Keycloak asks for the password even if the customer has a session there. */
data class AuthorizationRequest(
    val state: String,
    val nonce: String,
    val codeChallenge: String,
    val maxAge: Long? = null,
)

interface IdentityProvider {
    /** Pushes the request to Keycloak (PAR) and returns where to send the browser. */
    suspend fun authorizationUrl(request: AuthorizationRequest): String

    suspend fun exchangeCode(code: String, verifier: String): Tokens

    /** [scope] must be part of what the login asked for. Keycloak then leaves the rest out of the access token. */
    suspend fun refresh(refreshToken: String, scope: String): Tokens

    /** Ends the Keycloak session too, not just the portal's. */
    suspend fun logout(refreshToken: String)

    fun verifyIdToken(idToken: String, nonce: String, maxAge: Long? = null): IdClaims
}

/**
 * Keycloak client for the portal. Every call to Keycloak is authenticated with a signed client assertion,
 * and the token requests carry a DPoP proof, so the tokens are bound to the portal's key.
 */
class KeycloakClient(
    private val settings: OidcSettings,
    private val keys: ClientKeys,
    private val idTokens: IdTokenVerifier,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build(),
) : IdentityProvider {
    override suspend fun authorizationUrl(request: AuthorizationRequest): String {
        val fields = listOf(
            "response_type" to "code",
            "redirect_uri" to settings.redirectUri,
            "scope" to if (settings.staff) Scopes.STAFF_LOGIN else Scopes.LOGIN,
            "state" to request.state,
            "nonce" to request.nonce,
            "code_challenge" to request.codeChallenge,
            "code_challenge_method" to "S256",
        ) + stepUp(request.maxAge)
        val response = post(settings.parEndpoint, dpop = true, *fields.toTypedArray())
        if (response.statusCode() != HTTP_CREATED) throw failure("PAR", response)
        val requestUri = json(response)["request_uri"]?.jsonPrimitive?.content ?: throw failure("PAR", response)
        return "${settings.authorizationEndpoint}?client_id=${encode(settings.clientId)}" +
            "&request_uri=${encode(requestUri)}"
    }

    // max_age is counted in whole seconds, so a login earlier in the same second would still pass.
    // prompt=login makes Keycloak ask every time. auth_time is checked against max_age afterwards.
    private fun stepUp(maxAge: Long?) =
        if (maxAge == null) emptyList() else listOf("max_age" to maxAge.toString(), "prompt" to "login")

    override suspend fun exchangeCode(code: String, verifier: String): Tokens = tokens(
        "authorization code",
        "grant_type" to "authorization_code",
        "code" to code,
        "redirect_uri" to settings.redirectUri,
        "code_verifier" to verifier,
    )

    override suspend fun refresh(refreshToken: String, scope: String): Tokens =
        tokens("refresh", "grant_type" to "refresh_token", "refresh_token" to refreshToken, "scope" to scope)

    override suspend fun logout(refreshToken: String) {
        val response = post(settings.logoutEndpoint, dpop = false, "refresh_token" to refreshToken)
        if (response.statusCode() != HTTP_NO_CONTENT) throw failure("logout", response)
    }

    override fun verifyIdToken(idToken: String, nonce: String, maxAge: Long?) = idTokens.verify(idToken, nonce, maxAge)

    private suspend fun tokens(what: String, vararg fields: Pair<String, String>): Tokens {
        val response = post(settings.tokenEndpoint, dpop = true, *fields)
        val body = if (response.statusCode() == HTTP_OK) json(response) else JsonObject(emptyMap())
        fun text(name: String) = body[name]?.jsonPrimitive?.content
        val accessToken = text("access_token")
        val refreshToken = text("refresh_token")
        // A plain Bearer token here would mean the DPoP binding silently didn't happen.
        if (accessToken == null || refreshToken == null || text("token_type") != "DPoP") throw failure(what, response)
        return Tokens(accessToken, refreshToken, text("id_token"), body["expires_in"]?.jsonPrimitive?.longOrNull ?: 0)
    }

    private suspend fun post(url: String, dpop: Boolean, vararg fields: Pair<String, String>): HttpResponse<String> {
        val all = fields.toList() + listOf(
            "client_id" to settings.clientId,
            "client_assertion_type" to ASSERTION_TYPE,
            "client_assertion" to keys.clientAssertion(settings.clientId, settings.issuer),
        )
        val request = HttpRequest.newBuilder(URI(url))
            .timeout(REQUEST_TIMEOUT)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .apply { if (dpop) header("DPoP", keys.dpop.proof("POST", url)) }
            .POST(HttpRequest.BodyPublishers.ofString(all.joinToString("&") { "${it.first}=${encode(it.second)}" }))
            .build()
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
    }

    private fun json(response: HttpResponse<String>): JsonObject = Json.parseToJsonElement(response.body()).jsonObject

    // Keycloak's error body says what was wrong. It goes to the log, never to the browser.
    private fun failure(what: String, response: HttpResponse<String>) =
        OidcException("$what failed: ${response.statusCode()} ${response.body().take(MAX_LOGGED_BODY)}")

    private fun encode(value: String) = URLEncoder.encode(value, Charsets.UTF_8)

    private companion object {
        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)
        val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(10)
        const val ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val HTTP_NO_CONTENT = 204
        const val MAX_LOGGED_BODY = 300
    }
}
