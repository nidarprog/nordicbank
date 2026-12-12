@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jose.util.JSONObjectUtils
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import no.nordicbank.security.dpop.DpopKey
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Date
import java.util.UUID

// One access token per service. The one from the code exchange has both services in it. A client wouldn't
// use it, it is kept here to show that it exists.
class Login(
    val accountService: String,
    val ledgerService: String,
    val fromCodeExchange: String,
    val refreshToken: String,
)

// Plays the part of a third party app that logs a customer in the FAPI 2.0 way:
// PAR, PKCE (S256), private_key_jwt client authentication and DPoP-bound tokens.
class FintechClient(
    private val keycloak: String,
    private val issuer: String,
    private val clientId: String = "fintech-simulator",
    private val redirectUri: String = "https://localhost:3002/callback",
) {
    private val realmPath = "/realms/nordicbank/protocol/openid-connect"
    private val signingKey: ECKey = ECKeyGenerator(Curve.P_256)
        .keyID(UUID.randomUUID().toString())
        .keyUse(KeyUse.SIGNATURE)
        .algorithm(JWSAlgorithm.ES256)
        .generate()

    // The public half of the client's key, for Keycloak to fetch. The private half only lives in this process.
    fun publicJwks(): String = JWKSet(signingKey.toPublicJWK()).toString()

    // Full login for one customer. Returns one access token per service, all bound to dpopKey. The login asks for
    // both services, then each token comes from a refresh narrowed down to one of them.
    fun login(username: String, password: String, dpopKey: DpopKey, scope: String = "openid"): Login {
        val http = HttpClient.newHttpClient()
        val verifier = randomString()
        val state = randomString()

        // The authorization request goes to Keycloak directly. The browser only sees the request_uri.
        val both = "$scope account-service ledger-service"
        val pushed = par(http, dpopKey, listOf("state" to state, "scope" to both) + pkce(verifier) + assertion())
        require(pushed.statusCode() == 201) { "PAR failed: ${pushed.statusCode()} ${pushed.body()}" }
        val requestUri = JSONObjectUtils.parse(pushed.body())["request_uri"] as String

        val code = signIn(requestUri, username, password, state)
        val first = tokenRequest(
            http,
            dpopKey,
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to redirectUri,
            "code_verifier" to verifier,
        )
        val account = refresh(http, dpopKey, first.refreshToken, "$scope account-service")
        val ledger = refresh(http, dpopKey, account.refreshToken, "openid ledger-service")
        return Login(account.accessToken, ledger.accessToken, first.accessToken, ledger.refreshToken)
    }

    // Only the status, for checking whether Keycloak still takes the refresh token.
    fun refreshStatus(dpopKey: DpopKey, refreshToken: String): Int =
        send(HttpClient.newHttpClient(), dpopKey, "grant_type" to "refresh_token", "refresh_token" to refreshToken)
            .statusCode()

    private fun refresh(http: HttpClient, dpopKey: DpopKey, refreshToken: String, scope: String) =
        tokenRequest(http, dpopKey, "grant_type" to "refresh_token", "refresh_token" to refreshToken, "scope" to scope)

    // Status code from a PAR request with parts left out, for the negative checks.
    fun parStatus(withAssertion: Boolean = true, withChallenge: Boolean = true): Int {
        val fields = listOf("state" to randomString(), "scope" to "openid") +
            (if (withChallenge) pkce(randomString()) else emptyList()) +
            (if (withAssertion) assertion() else emptyList())
        return par(HttpClient.newHttpClient(), DpopKey(), fields).statusCode()
    }

    private fun par(http: HttpClient, dpopKey: DpopKey, fields: List<Pair<String, String>>): HttpResponse<String> {
        val parUrl = "$keycloak$realmPath/ext/par/request"
        val all = listOf(
            "response_type" to "code",
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "nonce" to randomString(),
        ) + fields
        val request = HttpRequest.newBuilder(URI(parUrl))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("DPoP", dpopKey.proof("POST", parUrl))
            .POST(HttpRequest.BodyPublishers.ofString(form(*all.toTypedArray())))
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun assertion() = listOf("client_assertion_type" to ASSERTION_TYPE, "client_assertion" to clientAssertion())

    // What a browser would do: open the login page, sign in, accept the consent screen, land on the callback.
    private fun signIn(requestUri: String, username: String, password: String, state: String): String {
        val location = KeycloakBrowser(keycloak, issuer).signIn(
            "$keycloak$realmPath/auth?client_id=$clientId&request_uri=${encode(requestUri)}",
            username,
            password,
            redirectUri,
        )
        val params = URI(location).rawQuery.split("&").associate {
            val (key, value) = it.split("=", limit = 2)
            key to URLDecoder.decode(value, Charsets.UTF_8)
        }
        require(params["state"] == state) { "state in callback does not match" }
        require(params["iss"] == issuer) { "iss in callback is ${params["iss"]}, expected $issuer" }
        return params["code"] ?: error("no code in callback: ${params["error"]} ${params["error_description"]}")
    }

    private fun tokenRequest(http: HttpClient, dpopKey: DpopKey, vararg fields: Pair<String, String>): Tokens {
        val response = send(http, dpopKey, *fields)
        require(response.statusCode() == 200) { "token request failed: ${response.statusCode()} ${response.body()}" }
        val json = JSONObjectUtils.parse(response.body())
        require(json["token_type"] == "DPoP") { "expected token_type DPoP, got ${json["token_type"]}" }
        return Tokens(json["access_token"] as String, json["refresh_token"] as String)
    }

    private fun send(http: HttpClient, dpopKey: DpopKey, vararg fields: Pair<String, String>): HttpResponse<String> {
        val tokenUrl = "$keycloak$realmPath/token"
        val body = form(
            *fields,
            "client_assertion_type" to ASSERTION_TYPE,
            "client_assertion" to clientAssertion(),
        )
        val request = HttpRequest.newBuilder(URI(tokenUrl))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("DPoP", dpopKey.proof("POST", tokenUrl))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private class Tokens(val accessToken: String, val refreshToken: String)

    // private_key_jwt (RFC 7523). New jti every time, Keycloak refuses reuse.
    private fun clientAssertion(): String {
        val now = Date()
        val claims = JWTClaimsSet.Builder()
            .issuer(clientId)
            .subject(clientId)
            .audience(issuer)
            .jwtID(UUID.randomUUID().toString())
            .issueTime(now)
            .expirationTime(Date(now.time + ASSERTION_LIFETIME_MS))
            .build()
        val header = JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType.JWT).keyID(signingKey.keyID).build()
        return SignedJWT(header, claims).apply { sign(ECDSASigner(signingKey)) }.serialize()
    }

    private companion object {
        const val ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
        const val ASSERTION_LIFETIME_MS = 60_000L
        val random = SecureRandom()

        fun randomString(): String = Base64URL.encode(ByteArray(32).also { random.nextBytes(it) }).toString()

        fun challenge(verifier: String): String =
            Base64URL.encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())).toString()

        fun pkce(verifier: String) = listOf("code_challenge" to challenge(verifier), "code_challenge_method" to "S256")

        fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

        fun form(vararg fields: Pair<String, String>) = fields.joinToString("&") { "${it.first}=${encode(it.second)}" }
    }
}
