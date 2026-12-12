package no.nordicbank.account

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.mockk
import no.nordicbank.account.audit.Outcomes
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.security.JwtSettings
import no.nordicbank.security.dpop.DpopKey
import no.nordicbank.security.dpop.InMemoryReplayCache
import no.nordicbank.security.redis.RedisConnection
import no.nordicbank.security.testing.TestTokens
import no.nordicbank.service.DatabaseSettings
import java.time.Instant
import java.util.UUID

class PaymentLimitRoutesTest :
    FunSpec({
        val tokens = TestTokens()
        val kari = UUID.randomUUID()
        val settings = AppSettings(
            database = DatabaseSettings("unused", "unused", "unused", 1, false),
            jwt = JwtSettings(tokens.issuer, "unused", tokens.audience),
            publicBaseUrl = "http://localhost:8081",
            redis = RedisConnection("unused"),
            kafka = KafkaConnection("unused"),
        )

        fun withApp(
            limits: FakePaymentLimits,
            audit: FakeAuditLog = FakeAuditLog(),
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            val repositories = Repositories(mockk(), mockk(), limits, mockk(), audit, FakePayees(), mockk())
            application { accountModule(settings, tokens.jwkProvider, repositories, InMemoryReplayCache()) }
            block()
        }

        fun HttpRequestBuilder.dpop(
            method: String,
            loggedInAt: Instant = Instant.now(),
            scope: String = "openid payments",
        ) {
            val key = DpopKey()
            val token = tokens.token(
                kari,
                dpopThumbprint = key.thumbprint,
                scope = scope,
                authTime = loggedInAt,
                client = "customer-portal",
            )
            header(HttpHeaders.Authorization, "DPoP $token")
            header("DPoP", key.proof(method, "http://localhost:8081/payment-limit", token))
        }

        suspend fun ApplicationTestBuilder.setLimit(
            amount: String,
            loggedInAt: Instant = Instant.now(),
            scope: String = "openid payments",
        ) = client.put("/payment-limit") {
            dpop("PUT", loggedInAt, scope)
            contentType(ContentType.Application.Json)
            setBody("""{"amount":"$amount"}""")
        }

        val oldLogin = Instant.now().minusSeconds(3600)

        test("without a limit of their own the customer gets the bank's") {
            withApp(FakePaymentLimits()) {
                client.get("/payment-limit") { dpop("GET") }.bodyAsText() shouldBe
                    """{"limit":{"amount":"10000.00","currency":"NOK"},""" +
                    """"bankLimit":{"amount":"10000.00","currency":"NOK"}}"""
            }
        }

        test("lowering the limit doesn't need a recent login") {
            val limits = FakePaymentLimits()
            withApp(limits) {
                val response = setLimit("2000.00", oldLogin)
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldContain """"limit":{"amount":"2000.00","currency":"NOK"}"""
                setLimit("0", oldLogin).status shouldBe HttpStatusCode.OK
            }
            limits.saved[kari] shouldBe 0
        }

        test("raising the limit needs a recent login") {
            val limits = FakePaymentLimits().apply { saved[kari] = 2000_00 }
            val audit = FakeAuditLog()
            withApp(limits, audit) {
                val refused = setLimit("5000.00", oldLogin)
                refused.status shouldBe HttpStatusCode.Unauthorized
                refused.bodyAsText() shouldBe """{"error":"insufficient_user_authentication"}"""
                limits.saved[kari] shouldBe 2000_00

                setLimit("5000.00", Instant.now().minusSeconds(30)).status shouldBe HttpStatusCode.OK
                limits.saved[kari] shouldBe 5000_00
            }
            // The change itself is audited by the repository, together with the save.
            audit.events.map { it.outcome } shouldBe listOf(Outcomes.NEEDS_LOGIN)
            audit.events.single().details["limit"] shouldBe "5000.00"
        }

        test("the limit can't go above the bank's, even right after login") {
            val limits = FakePaymentLimits()
            val audit = FakeAuditLog()
            withApp(limits, audit) {
                val response = setLimit("10000.01")
                response.status shouldBe HttpStatusCode.UnprocessableEntity
                response.bodyAsText() shouldBe """{"error":"above_bank_limit"}"""
            }
            limits.saved.size shouldBe 0
            audit.events.single().outcome shouldBe Outcomes.REFUSED
            audit.events.single().details["reason"] shouldBe "above_bank_limit"
        }

        test("a bad amount is refused") {
            withApp(FakePaymentLimits()) {
                listOf("abc", "-1", "1.001", "1,00", "").forEach {
                    setLimit(it).status shouldBe HttpStatusCode.BadRequest
                }
            }
        }

        test("changing the limit needs the payments scope") {
            val limits = FakePaymentLimits()
            withApp(limits) {
                setLimit("100.00", scope = "openid").status shouldBe HttpStatusCode.Forbidden
            }
            limits.saved.size shouldBe 0
        }
    })
