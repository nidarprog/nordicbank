package no.nordicbank.security.dpop

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.factories.DefaultJWSVerifierFactory
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.SignedJWT
import java.net.URI
import java.security.Key
import java.time.Clock
import java.time.Duration

sealed interface DpopResult {
    data object Valid : DpopResult

    data class Invalid(val reason: String) : DpopResult
}

// Resource server side of DPoP, RFC 9449 section 4.3. Nimbus does the signature check.
class DpopVerifier(
    private val replayCache: ReplayCache,
    private val clock: Clock = Clock.systemUTC(),
    private val maxAge: Duration = Duration.ofSeconds(DEFAULT_MAX_AGE_SECONDS),
    private val clockSkew: Duration = Duration.ofSeconds(DEFAULT_CLOCK_SKEW_SECONDS),
) {
    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    suspend fun verify(
        proof: String?,
        method: String,
        url: String,
        accessToken: String,
        expectedThumbprint: String?,
    ): DpopResult {
        if (proof.isNullOrBlank()) return invalid("missing DPoP header")
        if (expectedThumbprint.isNullOrBlank()) return invalid("access token is not DPoP bound")

        val jwt = runCatching { SignedJWT.parse(proof) }.getOrNull() ?: return invalid("proof is not a signed JWT")
        val header = jwt.header
        if (header.type != DPOP_TYPE) return invalid("wrong typ")
        if (header.algorithm !in ALLOWED_ALGORITHMS) return invalid("algorithm not allowed")

        val jwk = header.jwk ?: return invalid("no jwk in header")
        if (jwk.isPrivate) return invalid("jwk contains private key material")
        val publicKey = jwk.toPublicKeyOrNull() ?: return invalid("unsupported key type")
        val signatureOk = runCatching {
            jwt.verify(DefaultJWSVerifierFactory().createJWSVerifier(header, publicKey))
        }.getOrDefault(false)
        if (!signatureOk) return invalid("bad signature")

        val claims = jwt.jwtClaimsSet
        val jti = claims.jwtid
        if (jti.isNullOrBlank() || jti.length > MAX_JTI_LENGTH) return invalid("missing or oversized jti")
        if (claims.getStringClaim("htm") != method) return invalid("htm does not match")
        if (!sameUrl(claims.getStringClaim("htu"), url)) return invalid("htu does not match")

        val issuedAt = claims.issueTime?.toInstant() ?: return invalid("missing iat")
        val now = clock.instant()
        if (issuedAt.isAfter(now.plus(clockSkew))) return invalid("iat in the future")
        if (issuedAt.isBefore(now.minus(maxAge))) return invalid("proof too old")

        if (claims.getStringClaim("ath") != Dpop.accessTokenHash(accessToken)) return invalid("ath does not match")
        if (jwk.computeThumbprint().toString() != expectedThumbprint) return invalid("key does not match cnf.jkt")

        // Last, so a proof that fails any other check does not use up its jti.
        if (!replayCache.firstUse("$expectedThumbprint:$jti", maxAge.plus(clockSkew))) return invalid("jti reused")

        return DpopResult.Valid
    }

    private fun invalid(reason: String) = DpopResult.Invalid(reason)

    private fun JWK.toPublicKeyOrNull(): Key? = when (this) {
        is ECKey -> toECPublicKey()
        is RSAKey -> toRSAPublicKey()
        else -> null
    }

    companion object {
        private val DPOP_TYPE = JOSEObjectType("dpop+jwt")
        private const val MAX_JTI_LENGTH = 256
        private const val DEFAULT_MAX_AGE_SECONDS = 60L
        private const val DEFAULT_CLOCK_SKEW_SECONDS = 5L
        private const val HTTP_PORT = 80
        private const val HTTPS_PORT = 443
        val ALLOWED_ALGORITHMS = setOf(JWSAlgorithm.ES256, JWSAlgorithm.PS256)

        // Ignores query and fragment. Scheme and host are case insensitive.
        fun sameUrl(htu: String?, expected: String): Boolean {
            val a = htu?.let { runCatching { URI(it) }.getOrNull() }
            val b = URI(expected)
            return a != null &&
                a.scheme?.equals(b.scheme, ignoreCase = true) == true &&
                a.host?.equals(b.host, ignoreCase = true) == true &&
                a.effectivePort() == b.effectivePort() &&
                a.rawPath.orEmpty().ifEmpty { "/" } == b.rawPath.orEmpty().ifEmpty { "/" }
        }

        private fun URI.effectivePort(): Int = when {
            port != -1 -> port
            scheme.equals("https", ignoreCase = true) -> HTTPS_PORT
            else -> HTTP_PORT
        }
    }
}
