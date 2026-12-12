package no.nordicbank.security

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import no.nordicbank.security.dpop.DpopKey
import no.nordicbank.security.dpop.DpopVerifier
import no.nordicbank.security.dpop.InMemoryReplayCache
import no.nordicbank.security.testing.TestTokens

class DpopAuthenticationTest :
    FunSpec({
        val tokens = TestTokens()
        val baseUrl = "http://localhost:8081"
        val url = "$baseUrl/secret"

        suspend fun call(authorization: String?, dpop: String?): HttpResponse {
            lateinit var response: HttpResponse
            testApplication {
                application {
                    installJwtAuthentication(
                        JwtSettings(tokens.issuer, "unused", tokens.audience),
                        tokens.jwkProvider,
                        DpopConfig(DpopVerifier(InMemoryReplayCache()), baseUrl),
                    )
                    routing { authenticate(KEYCLOAK_AUTH) { get("/secret") { call.respondText("ok") } } }
                }
                response = client.get("/secret") {
                    if (authorization != null) header(HttpHeaders.Authorization, authorization)
                    if (dpop != null) header("DPoP", dpop)
                }
            }
            return response
        }

        test("DPoP-bound token with matching proof is accepted") {
            val key = DpopKey()
            val token = tokens.token(dpopThumbprint = key.thumbprint)
            call("DPoP $token", key.proof("GET", url, token)).status shouldBe HttpStatusCode.OK
        }

        test("bound token sent as Bearer is rejected") {
            val key = DpopKey()
            val token = tokens.token(dpopThumbprint = key.thumbprint)
            call("Bearer $token", key.proof("GET", url, token)).status shouldBe HttpStatusCode.Unauthorized
        }

        test("stolen token without the key is rejected") {
            val token = tokens.token(dpopThumbprint = DpopKey().thumbprint)
            call("DPoP $token", DpopKey().proof("GET", url, token)).status shouldBe HttpStatusCode.Unauthorized
        }

        test("unbound token is rejected even with a proof") {
            val key = DpopKey()
            val token = tokens.token()
            call("DPoP $token", key.proof("GET", url, token)).status shouldBe HttpStatusCode.Unauthorized
        }

        test("missing proof gives 401 with DPoP challenge") {
            val token = tokens.token(dpopThumbprint = DpopKey().thumbprint)
            val response = call("DPoP $token", null)
            response.status shouldBe HttpStatusCode.Unauthorized
            response.headers[HttpHeaders.WWWAuthenticate].orEmpty() shouldStartWith "DPoP"
        }
    })
