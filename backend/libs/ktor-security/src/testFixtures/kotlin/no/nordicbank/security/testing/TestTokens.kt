package no.nordicbank.security.testing

import com.auth0.jwk.Jwk
import com.auth0.jwk.JwkProvider
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Signs test access tokens with a throwaway RSA key and exposes that key as a [JwkProvider],
 * so authentication can be tested end to end without a running Keycloak.
 */
class TestTokens(
    val issuer: String = "http://localhost:8443/realms/nordicbank",
    val audience: String = "account-service",
    private val keyId: String = "test-key",
) {
    private val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val publicKey = keyPair.public as RSAPublicKey
    private val algorithm = Algorithm.RSA256(publicKey, keyPair.private as RSAPrivateKey)

    val jwkProvider: JwkProvider = JwkProvider { kid ->
        require(kid == keyId) { "unknown kid $kid" }
        Jwk.fromValues(
            mapOf(
                "kty" to "RSA",
                "kid" to keyId,
                "alg" to "RS256",
                "use" to "sig",
                "n" to publicKey.modulus.toBase64Url(),
                "e" to publicKey.publicExponent.toBase64Url(),
            ),
        )
    }

    @Suppress("LongParameterList")
    fun token(
        subject: UUID = UUID.randomUUID(),
        roles: List<String> = listOf("customer"),
        issuer: String = this.issuer,
        audience: String = this.audience,
        expiresAt: Instant = Instant.now().plusSeconds(300),
        signWith: Algorithm = algorithm,
        dpopThumbprint: String? = null,
        scope: String? = null,
        authTime: Instant? = Instant.now(),
        client: String? = null,
        acr: String? = null,
        name: String? = null,
    ): String = JWT.create()
        .withKeyId(keyId)
        .withIssuer(issuer)
        .withAudience(audience)
        .withSubject(subject.toString())
        .withIssuedAt(Instant.now())
        .withExpiresAt(expiresAt)
        .withClaim("realm_access", mapOf("roles" to roles))
        .apply { if (dpopThumbprint != null) withClaim("cnf", mapOf("jkt" to dpopThumbprint)) }
        .apply { if (scope != null) withClaim("scope", scope) }
        .apply { if (authTime != null) withClaim("auth_time", authTime.epochSecond) }
        .apply { if (client != null) withClaim("azp", client) }
        .apply { if (acr != null) withClaim("acr", acr) }
        .apply { if (name != null) withClaim("name", name) }
        .sign(signWith)

    /** A token signed by a different key that claims the same `kid`. */
    fun forgedToken(subject: UUID = UUID.randomUUID()): String {
        val otherKeys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val forger = Algorithm.RSA256(otherKeys.public as RSAPublicKey, otherKeys.private as RSAPrivateKey)
        return token(subject = subject, signWith = forger)
    }

    private fun java.math.BigInteger.toBase64Url(): String {
        val bytes = toByteArray().let { if (it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
