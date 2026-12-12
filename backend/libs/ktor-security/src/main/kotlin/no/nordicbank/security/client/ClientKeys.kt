package no.nordicbank.security.client

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import no.nordicbank.security.dpop.DpopKey
import java.util.Date
import java.util.UUID

/**
 * A confidential client's keys. They are made at startup and only kept in memory. Keycloak reads the public
 * signing key from the client's /.well-known/jwks.json, so there is no client secret anywhere. Tokens are
 * bound to [dpop], so a stolen token is useless without it.
 */
class ClientKeys(
    private val signing: ECKey = ECKeyGenerator(Curve.P_256)
        .keyID(UUID.randomUUID().toString())
        .keyUse(KeyUse.SIGNATURE)
        .algorithm(JWSAlgorithm.ES256)
        .generate(),
    val dpop: DpopKey = DpopKey(),
) {
    fun publicJwks(): String = JWKSet(signing.toPublicJWK()).toString()

    // private_key_jwt (RFC 7523). Keycloak refuses a jti it has seen, so every call makes a new one.
    fun clientAssertion(clientId: String, audience: String): String {
        val now = Date()
        val claims = JWTClaimsSet.Builder()
            .issuer(clientId)
            .subject(clientId)
            .audience(audience)
            .jwtID(UUID.randomUUID().toString())
            .issueTime(now)
            .expirationTime(Date(now.time + ASSERTION_LIFETIME_MS))
            .build()
        val header = JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType.JWT).keyID(signing.keyID).build()
        return SignedJWT(header, claims).apply { sign(ECDSASigner(signing)) }.serialize()
    }

    private companion object {
        const val ASSERTION_LIFETIME_MS = 60_000L
    }
}
