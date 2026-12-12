package no.nordicbank.security.dpop

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Instant
import java.util.Date

class DpopVerifierTest :
    FunSpec({
        val url = "http://localhost:8081/accounts"
        val token = "access-token-value"
        val key = DpopKey()

        fun verifier() = DpopVerifier(InMemoryReplayCache())

        suspend fun DpopVerifier.check(
            proof: String?,
            method: String = "GET",
            requestUrl: String = url,
            accessToken: String = token,
            thumbprint: String? = key.thumbprint,
        ) = verify(proof, method, requestUrl, accessToken, thumbprint)

        fun reason(result: DpopResult) = (result as DpopResult.Invalid).reason

        test("valid proof is accepted") {
            verifier().check(key.proof("GET", url, token)) shouldBe DpopResult.Valid
        }

        test("query string and host case don't matter for htu") {
            verifier().check(key.proof("GET", "http://LOCALHOST:8081/accounts?y=2", token)) shouldBe DpopResult.Valid
        }

        test("proof without ath") {
            verifier().check(key.proof("GET", url)).shouldBeInstanceOf<DpopResult.Invalid>()
        }

        test("same proof twice is rejected") {
            val v = verifier()
            val proof = key.proof("GET", url, token)
            v.check(proof) shouldBe DpopResult.Valid
            reason(v.check(proof)) shouldBe "jti reused"
        }

        test("missing proof") { reason(verifier().check(null)) shouldBe "missing DPoP header" }

        test("token without cnf.jkt is not accepted with DPoP") {
            reason(verifier().check(key.proof("GET", url, token), thumbprint = null)) shouldBe
                "access token is not DPoP bound"
        }

        test("proof signed by another key than the token is bound to") {
            reason(verifier().check(DpopKey().proof("GET", url, token))) shouldBe "key does not match cnf.jkt"
        }

        test("wrong method") {
            reason(verifier().check(key.proof("POST", url, token))) shouldBe "htm does not match"
        }

        test("wrong url") {
            reason(verifier().check(key.proof("GET", "http://localhost:8081/payments", token))) shouldBe
                "htu does not match"
        }

        test("proof for another access token") {
            reason(verifier().check(key.proof("GET", url, "other-token"))) shouldBe "ath does not match"
        }

        test("old proof") {
            val old = key.proof("GET", url, token, issuedAt = Instant.now().minusSeconds(120))
            reason(verifier().check(old)) shouldBe "proof too old"
        }

        test("proof from the future") {
            val future = key.proof("GET", url, token, issuedAt = Instant.now().plusSeconds(120))
            reason(verifier().check(future)) shouldBe "iat in the future"
        }

        test("garbage") { reason(verifier().check("abc.def")) shouldBe "proof is not a signed JWT" }

        test("wrong typ") {
            val header = JWSHeader.Builder(
                JWSAlgorithm.ES256,
            ).type(JOSEObjectType.JWT).jwk(key.key.toPublicJWK()).build()
            reason(verifier().check(sign(header, claims(url, token)) { it.sign(ECDSASigner(key.key)) })) shouldBe
                "wrong typ"
        }

        test("symmetric algorithm is not allowed") {
            val header = JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType("dpop+jwt")).build()
            val proof = sign(header, claims(url, token)) { it.sign(MACSigner(ByteArray(32) { 1 })) }
            reason(verifier().check(proof)) shouldBe "algorithm not allowed"
        }

        test("private key in header is rejected") {
            // Nimbus won't build this header, so put it together by hand.
            val headerJson = """{"typ":"dpop+jwt","alg":"ES256","jwk":${key.key.toJSONString()}}"""
            val payload = Base64URL.encode(claims(url, token).toString())
            verifier().check("${Base64URL.encode(headerJson)}.$payload.AAAA").shouldBeInstanceOf<DpopResult.Invalid>()
        }

        test("tampered payload fails signature check") {
            val proof = key.proof("GET", url, token)
            val parts = proof.split(".")
            val otherPayload = key.proof("GET", url, token).split(".")[1]
            reason(verifier().check("${parts[0]}.$otherPayload.${parts[2]}")) shouldBe "bad signature"
        }

        test("a rejected proof does not use up its jti") {
            val v = verifier()
            val proof = key.proof("GET", url, token)
            reason(v.check(proof, method = "POST")) shouldBe "htm does not match"
            v.check(proof) shouldBe DpopResult.Valid
        }
    })

private fun claims(url: String, token: String) = JWTClaimsSet.Builder()
    .jwtID("id-1")
    .claim("htm", "GET")
    .claim("htu", url)
    .claim("ath", Dpop.accessTokenHash(token))
    .issueTime(Date())
    .build()

private fun sign(header: JWSHeader, claims: JWTClaimsSet, signer: (SignedJWT) -> Unit) =
    SignedJWT(header, claims).also(signer).serialize()
