package no.nordicbank.security.dpop

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.security.MessageDigest
import java.time.Instant
import java.util.Date
import java.util.UUID

object Dpop {
    fun accessTokenHash(accessToken: String): String =
        Base64URL.encode(MessageDigest.getInstance("SHA-256").digest(accessToken.toByteArray(Charsets.US_ASCII)))
            .toString()
}

/** Client side: an EC key pair that signs DPoP proofs. Used by the e2e client and in tests. */
class DpopKey(val key: ECKey = ECKeyGenerator(Curve.P_256).keyID(UUID.randomUUID().toString()).generate()) {
    val thumbprint: String get() = key.computeThumbprint().toString()

    fun proof(
        method: String,
        url: String,
        accessToken: String? = null,
        issuedAt: Instant = Instant.now(),
        jti: String = UUID.randomUUID().toString(),
    ): String {
        val header = JWSHeader.Builder(JWSAlgorithm.ES256)
            .type(JOSEObjectType("dpop+jwt"))
            .jwk(key.toPublicJWK())
            .build()
        val claims = JWTClaimsSet.Builder()
            .jwtID(jti)
            .claim("htm", method)
            .claim("htu", url)
            .issueTime(Date.from(issuedAt))
            .apply { if (accessToken != null) claim("ath", Dpop.accessTokenHash(accessToken)) }
            .build()
        return SignedJWT(header, claims).apply { sign(ECDSASigner(key)) }.serialize()
    }
}
