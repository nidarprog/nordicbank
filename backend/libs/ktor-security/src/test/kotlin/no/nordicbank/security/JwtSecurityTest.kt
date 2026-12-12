package no.nordicbank.security

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.auth.authenticate
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import no.nordicbank.security.testing.TestTokens
import java.time.Duration
import java.time.Instant

class JwtSecurityTest :
    FunSpec({
        val tokens = TestTokens()

        fun Application.protectedApp() {
            installJwtAuthentication(JwtSettings(tokens.issuer, "unused", tokens.audience), tokens.jwkProvider)
            routing {
                authenticate(KEYCLOAK_AUTH) {
                    get("/secret") {
                        val principal = call.requireRole("customer") ?: return@get
                        call.respondText(principal.subjectId().toString())
                    }
                    get("/pay") {
                        call.requireScope("payments") ?: return@get
                        call.respondText("ok")
                    }
                    get("/big-payment") {
                        if (!call.requireRecentLogin(Duration.ofMinutes(5))) return@get
                        call.respondText("ok")
                    }
                }
            }
        }

        suspend fun statusFor(token: String?, path: String = "/secret"): HttpStatusCode {
            var status = HttpStatusCode.OK
            testApplication {
                application { protectedApp() }
                status = client.get(path) {
                    if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
                }.status
            }
            return status
        }

        test("valid token is accepted") { statusFor(tokens.token()) shouldBe HttpStatusCode.OK }
        test("scope granted in the token is accepted") {
            statusFor(tokens.token(scope = "openid payments"), "/pay") shouldBe HttpStatusCode.OK
        }
        test("token without the scope gets 403") {
            statusFor(tokens.token(scope = "openid"), "/pay") shouldBe HttpStatusCode.Forbidden
            statusFor(tokens.token(), "/pay") shouldBe HttpStatusCode.Forbidden
        }
        test("scope is matched as a whole word") {
            statusFor(tokens.token(scope = "openid payments-read"), "/pay") shouldBe HttpStatusCode.Forbidden
        }
        test("a recent login passes the step-up check") {
            statusFor(tokens.token(authTime = Instant.now().minusSeconds(60)), "/big-payment") shouldBe
                HttpStatusCode.OK
        }
        test("an old login, or none recorded, gets 401 asking for a new login") {
            testApplication {
                application { protectedApp() }
                val old = tokens.token(authTime = Instant.now().minusSeconds(600))
                val response = client.get("/big-payment") { header(HttpHeaders.Authorization, "Bearer $old") }
                response.status shouldBe HttpStatusCode.Unauthorized
                response.headers[HttpHeaders.WWWAuthenticate].orEmpty() shouldContain
                    """error="insufficient_user_authentication""""
                response.headers[HttpHeaders.WWWAuthenticate].orEmpty() shouldContain """max_age="300""""
            }
            statusFor(tokens.token(authTime = null), "/big-payment") shouldBe HttpStatusCode.Unauthorized
        }
        test("missing token is rejected") { statusFor(null) shouldBe HttpStatusCode.Unauthorized }
        test("garbage token is rejected") { statusFor("not-a-jwt") shouldBe HttpStatusCode.Unauthorized }
        test("token signed by another key is rejected") {
            statusFor(tokens.forgedToken()) shouldBe HttpStatusCode.Unauthorized
        }
        test("wrong issuer is rejected") {
            statusFor(tokens.token(issuer = "https://evil.example/realms/nordicbank")) shouldBe
                HttpStatusCode.Unauthorized
        }
        test("wrong audience is rejected") {
            statusFor(tokens.token(audience = "payment-service")) shouldBe HttpStatusCode.Unauthorized
        }
        test("expired token is rejected") {
            statusFor(tokens.token(expiresAt = Instant.now().minusSeconds(60))) shouldBe HttpStatusCode.Unauthorized
        }
        test("token without required role is forbidden") {
            statusFor(tokens.token(roles = listOf("fintech-partner"))) shouldBe HttpStatusCode.Forbidden
        }
    })
