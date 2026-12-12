package no.nordicbank.portal.oidc

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.Date

class IdTokenVerifierTest :
    FunSpec({
        val issuer = "http://localhost:8443/realms/nordicbank"
        val keycloakKey: ECKey = ECKeyGenerator(Curve.P_256).keyID("kc-1").generate()
        val rsaKey = RSAKeyGenerator(2048).keyID("kc-rsa").generate()
        val verifier = IdTokenVerifier(
            ImmutableJWKSet<SecurityContext>(JWKSet(listOf(keycloakKey.toPublicJWK(), rsaKey.toPublicJWK()))),
            issuer,
            "customer-portal",
        )

        fun claims(
            nonce: String = "n-1",
            audience: String = "customer-portal",
            iss: String = issuer,
            expiresInSeconds: Long = 300,
            loggedInSecondsAgo: Long = 5,
        ) = JWTClaimsSet.Builder()
            .issuer(iss)
            .subject("3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c01")
            .audience(audience)
            .issueTime(Date())
            .expirationTime(Date(System.currentTimeMillis() + expiresInSeconds * 1000))
            .claim("nonce", nonce)
            .claim("name", "Kari Nordmann")
            .claim("auth_time", System.currentTimeMillis() / 1000 - loggedInSecondsAgo)
            .build()

        fun token(claims: JWTClaimsSet = claims(), key: ECKey = keycloakKey): String =
            SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.keyID).build(), claims)
                .apply { sign(ECDSASigner(key)) }
                .serialize()

        test("a token signed by Keycloak for this login is accepted") {
            val claims = verifier.verify(token(), "n-1")
            claims.subject shouldBe "3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c01"
            claims.name shouldBe "Kari Nordmann"
        }

        test("a token from another login (other nonce) is refused") {
            shouldThrow<OidcException> { verifier.verify(token(claims(nonce = "n-2")), "n-1") }
        }

        test("a token for another client or from another issuer is refused") {
            shouldThrow<OidcException> { verifier.verify(token(claims(audience = "fintech-simulator")), "n-1") }
            shouldThrow<OidcException> { verifier.verify(token(claims(iss = "http://evil.example")), "n-1") }
        }

        test("an expired token is refused") {
            shouldThrow<OidcException> { verifier.verify(token(claims(expiresInSeconds = -600)), "n-1") }
        }

        test("a token signed with a key Keycloak doesn't have is refused") {
            val other = ECKeyGenerator(Curve.P_256).keyID("kc-1").generate()
            shouldThrow<OidcException> { verifier.verify(token(key = other), "n-1") }
        }

        test("only ES256 is accepted, even with a key Keycloak does have") {
            val rs256 = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("kc-rsa").build(), claims())
                .apply { sign(RSASSASigner(rsaKey)) }
                .serialize()
            shouldThrow<OidcException> { verifier.verify(rs256, "n-1") }
        }

        test("when a new login was asked for, an old auth_time is refused") {
            verifier.verify(token(claims(loggedInSecondsAgo = 5)), "n-1", maxAge = 0).name shouldBe "Kari Nordmann"
            shouldThrow<OidcException> { verifier.verify(token(claims(loggedInSecondsAgo = 900)), "n-1", maxAge = 0) }
            verifier.verify(token(claims(loggedInSecondsAgo = 900)), "n-1").name shouldBe "Kari Nordmann"
        }

        test("garbage is refused") {
            shouldThrow<OidcException> { verifier.verify("not.a.token", "n-1") }
        }
    })
