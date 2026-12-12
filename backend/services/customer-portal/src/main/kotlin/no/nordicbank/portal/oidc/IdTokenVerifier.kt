package no.nordicbank.portal.oidc

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.proc.BadJOSEException
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import java.text.ParseException
import java.time.Clock

data class IdClaims(val subject: String, val name: String, val authTime: Long?)

/**
 * Checks the ID token from the code exchange: ES256 signature with a key from Keycloak's JWKS, exact issuer,
 * the portal as audience, not expired, and the nonce from this login. Only then is the subject trusted.
 * When the login asked for [maxAge], auth_time must show the customer really logged in that recently
 * (OpenID Connect Core 3.1.3.7), and not just came back on an old Keycloak session.
 */
class IdTokenVerifier(
    private val keys: JWKSource<SecurityContext>,
    private val issuer: String,
    private val clientId: String,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun verify(idToken: String, nonce: String, maxAge: Long? = null): IdClaims {
        val processor = DefaultJWTProcessor<SecurityContext>().apply {
            jwsKeySelector = JWSVerificationKeySelector(JWSAlgorithm.ES256, keys)
            jwtClaimsSetVerifier = DefaultJWTClaimsVerifier(
                clientId,
                JWTClaimsSet.Builder().issuer(issuer).claim("nonce", nonce).build(),
                setOf("sub", "exp", "iat"),
            )
        }
        val claims = try {
            processor.process(idToken, null)
        } catch (e: BadJOSEException) {
            throw OidcException("ID token rejected: ${e.message}", e)
        } catch (e: ParseException) {
            throw OidcException("ID token could not be parsed", e)
        }
        val authTime = claims.getLongClaim("auth_time")
        if (maxAge != null) checkRecent(authTime, maxAge)
        return IdClaims(claims.subject, claims.getStringClaim("name") ?: claims.subject, authTime)
    }

    private fun checkRecent(authTime: Long?, maxAge: Long) {
        if (authTime == null || clock.instant().epochSecond - authTime > maxAge + CLOCK_SKEW) {
            throw OidcException("ID token auth_time $authTime is older than max_age $maxAge")
        }
    }

    private companion object {
        const val CLOCK_SKEW = 60L
    }
}
