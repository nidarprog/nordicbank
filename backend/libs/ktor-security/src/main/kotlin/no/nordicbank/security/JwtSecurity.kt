package no.nordicbank.security

import com.auth0.jwk.JwkProvider
import com.auth0.jwk.JwkProviderBuilder
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.log
import io.ktor.server.auth.authentication
import io.ktor.server.auth.jwt.JWTCredential
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.auth.parseAuthorizationHeader
import io.ktor.server.auth.principal
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import no.nordicbank.security.dpop.DpopResult
import no.nordicbank.security.dpop.DpopVerifier
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

const val KEYCLOAK_AUTH = "keycloak"

/**
 * [issuer] must match `iss` exactly. [jwksUrl] can be an internal address, so services
 * don't have to go through the public hostname to fetch keys.
 */
data class JwtSettings(val issuer: String, val jwksUrl: String, val audience: String, val leewaySeconds: Long = 5)

/**
 * When set, only DPoP-bound tokens are accepted. [publicBaseUrl] is the URL clients use to reach the
 * service (for example http://localhost:8081). It is used to check `htu` instead of trusting the Host header.
 */
class DpopConfig(val verifier: DpopVerifier, val publicBaseUrl: String)

private const val JWKS_CACHE_SIZE = 10L
private const val JWKS_CACHE_HOURS = 12L
private const val JWKS_FETCHES_PER_MINUTE = 10L

// Rate limited so random kid values can't be used to hammer Keycloak.
fun keycloakJwkProvider(jwksUrl: String): JwkProvider = JwkProviderBuilder(URI(jwksUrl).toURL())
    .cached(JWKS_CACHE_SIZE, JWKS_CACHE_HOURS, TimeUnit.HOURS)
    .rateLimited(JWKS_FETCHES_PER_MINUTE, 1, TimeUnit.MINUTES)
    .build()

/**
 * The signing key is picked by kid from Keycloak's JWKS and the algorithm comes from that key,
 * not from the token header.
 */
fun Application.installJwtAuthentication(settings: JwtSettings, jwkProvider: JwkProvider, dpop: DpopConfig? = null) {
    authentication {
        jwt(KEYCLOAK_AUTH) {
            realm = "nordicbank"
            if (dpop != null) authSchemes("DPoP")
            verifier(jwkProvider, settings.issuer) {
                withAudience(settings.audience)
                acceptLeeway(settings.leewaySeconds)
            }
            validate { credential ->
                when {
                    credential.payload.subject?.toUuidOrNull() == null -> null
                    dpop != null && !checkDpop(dpop, credential) -> null
                    else -> JWTPrincipal(credential.payload)
                }
            }
            challenge { _, _ ->
                if (dpop != null) call.response.header(HttpHeaders.WWWAuthenticate, """DPoP algs="ES256 PS256"""")
                call.respondError(HttpStatusCode.Unauthorized, "invalid_token")
            }
        }
    }
}

private suspend fun ApplicationCall.checkDpop(dpop: DpopConfig, credential: JWTCredential): Boolean {
    val accessToken = (request.parseAuthorizationHeader() as? HttpAuthHeader.Single)?.blob ?: return false
    val result = dpop.verifier.verify(
        proof = request.headers.getAll("DPoP")?.singleOrNull(),
        method = request.httpMethod.value,
        url = dpop.publicBaseUrl.trimEnd('/') + request.path(),
        accessToken = accessToken,
        expectedThumbprint = credential.payload.getClaim("cnf").asMap()?.get("jkt") as? String,
    )
    if (result is DpopResult.Invalid) application.log.info("DPoP rejected: {}", result.reason)
    return result is DpopResult.Valid
}

fun JWTPrincipal.realmRoles(): Set<String> {
    val realmAccess = payload.getClaim("realm_access").asMap() ?: return emptySet()
    return (realmAccess["roles"] as? List<*>).orEmpty().filterIsInstance<String>().toSet()
}

fun JWTPrincipal.subjectId(): UUID = requireNotNull(payload.subject?.toUuidOrNull()) { "subject is validated at login" }

/** Responds 403 and returns null if the caller doesn't have [role]. Use inside authenticate(KEYCLOAK_AUTH). */
suspend fun ApplicationCall.requireRole(role: String): JWTPrincipal? {
    val principal = principal<JWTPrincipal>()
    if (principal == null || role !in principal.realmRoles()) {
        respondError(HttpStatusCode.Forbidden, "insufficient_role")
        return null
    }
    return principal
}

fun JWTPrincipal.scopes(): Set<String> =
    payload.getClaim("scope").asString().orEmpty().split(" ").filter { it.isNotBlank() }.toSet()

/** Responds 403 and returns null unless the token was granted [scope], for example one the customer consented to. */
suspend fun ApplicationCall.requireScope(scope: String): JWTPrincipal? {
    val principal = principal<JWTPrincipal>()
    if (principal == null || scope !in principal.scopes()) {
        respondError(HttpStatusCode.Forbidden, "insufficient_scope")
        return null
    }
    return principal
}

/**
 * Step-up (RFC 9470). True if the customer logged in at most [maxAge] ago, going by `auth_time`. Otherwise
 * answers 401 with error="insufficient_user_authentication" and max_age in WWW-Authenticate, which tells the
 * client to send the customer through login again before retrying.
 */
suspend fun ApplicationCall.requireRecentLogin(maxAge: Duration, clock: Clock = Clock.systemUTC()): Boolean {
    val authTime = principal<JWTPrincipal>()?.payload?.getClaim("auth_time")?.asLong()
    val recent = authTime != null && clock.instant().epochSecond - authTime <= maxAge.seconds
    if (!recent) {
        response.header(
            HttpHeaders.WWWAuthenticate,
            """DPoP error="insufficient_user_authentication", """ +
                """error_description="A more recent login is needed", max_age="${maxAge.seconds}"""",
        )
        respondError(HttpStatusCode.Unauthorized, "insufficient_user_authentication")
    }
    return recent
}

private fun String.toUuidOrNull(): UUID? = runCatching { UUID.fromString(this) }.getOrNull()

// Plain text so it works without content negotiation installed.
private suspend fun ApplicationCall.respondError(status: HttpStatusCode, code: String) =
    respondText("""{"error":"$code"}""", ContentType.Application.Json, status)
