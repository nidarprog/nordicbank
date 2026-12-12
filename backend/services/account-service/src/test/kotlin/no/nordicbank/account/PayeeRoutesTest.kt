package no.nordicbank.account

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.mockk
import no.nordicbank.account.payee.MAX_PAYEES
import no.nordicbank.account.payee.Payee
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.security.JwtSettings
import no.nordicbank.security.dpop.DpopKey
import no.nordicbank.security.dpop.InMemoryReplayCache
import no.nordicbank.security.redis.RedisConnection
import no.nordicbank.security.testing.TestTokens
import no.nordicbank.service.DatabaseSettings
import java.util.UUID

class PayeeRoutesTest :
    FunSpec({
        val tokens = TestTokens()
        val kari = UUID.randomUUID()
        val ola = UUID.randomUUID()
        val settings = AppSettings(
            database = DatabaseSettings("unused", "unused", "unused", 1, false),
            jwt = JwtSettings(tokens.issuer, "unused", tokens.audience),
            publicBaseUrl = "http://localhost:8081",
            redis = RedisConnection("unused"),
            kafka = KafkaConnection("unused"),
        )

        fun withApp(payees: FakePayees, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
            val repositories =
                Repositories(mockk(), mockk(), FakePaymentLimits(), mockk(), FakeAuditLog(), payees, mockk())
            application { accountModule(settings, tokens.jwkProvider, repositories, InMemoryReplayCache()) }
            block()
        }

        fun HttpRequestBuilder.dpop(method: String, path: String, subject: UUID, scope: String = "openid payments") {
            val key = DpopKey()
            val token = tokens.token(subject, dpopThumbprint = key.thumbprint, scope = scope)
            header(HttpHeaders.Authorization, "DPoP $token")
            header("DPoP", key.proof(method, "http://localhost:8081$path", token))
        }

        suspend fun ApplicationTestBuilder.add(subject: UUID, json: String, scope: String = "openid payments") =
            client.post("/payees") {
                dpop("POST", "/payees", subject, scope)
                contentType(ContentType.Application.Json)
                setBody(json)
            }

        val olaJson = """{"name":"  Ola  ","iban":"NO0300000000033"}"""

        test("a customer saves a payee, sees it, and can't save the same account number twice") {
            val payees = FakePayees()
            withApp(payees) {
                val added = add(kari, olaJson)
                added.status shouldBe HttpStatusCode.Created
                added.bodyAsText() shouldStartWith """{"id":""""
                add(kari, olaJson.replace("Ola", "Ola N")).status shouldBe HttpStatusCode.Conflict

                val list = client.get("/payees") { dpop("GET", "/payees", kari) }.bodyAsText()
                val id = payees.saved.getValue(kari).single().id
                list shouldBe """[{"id":"$id","name":"Ola","iban":"NO0300000000033"}]"""
                client.get("/payees") { dpop("GET", "/payees", ola) }.bodyAsText() shouldBe "[]"
            }
        }

        test("a name or account number that isn't valid is refused") {
            withApp(FakePayees()) {
                add(kari, """{"name":" ","iban":"NO0300000000033"}""").status shouldBe HttpStatusCode.BadRequest
                add(kari, """{"name":"Ola","iban":"not an iban"}""").status shouldBe HttpStatusCode.BadRequest
                add(kari, """{"name":"${"x".repeat(71)}","iban":"NO0300000000033"}""").status shouldBe
                    HttpStatusCode.BadRequest
                add(kari, """{"name":"Ola\u0007","iban":"NO0300000000033"}""").status shouldBe HttpStatusCode.BadRequest
            }
        }

        test("changing payees needs the payments scope") {
            withApp(FakePayees()) {
                add(kari, olaJson, scope = "openid").status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("a customer can't have more than the limit") {
            val payees = FakePayees()
            // Straight into the fake: fifty requests would hit the rate limit first.
            payees.saved[kari] = MutableList(MAX_PAYEES) {
                Payee(UUID.randomUUID(), "P$it", "NO03000000${"%05d".format(it)}")
            }
            withApp(payees) {
                val full = add(kari, """{"name":"One more","iban":"NO0300000099999"}""")
                full.status shouldBe HttpStatusCode.UnprocessableEntity
                full.bodyAsText() shouldBe """{"error":"too_many_payees"}"""
            }
        }

        test("only the owner can remove a payee, and someone else's looks like one that isn't there") {
            val payees = FakePayees()
            withApp(payees) {
                add(kari, olaJson)
                val id = payees.saved.getValue(kari).single().id
                val path = "/payees/$id"
                client.delete(path) { dpop("DELETE", path, ola) }.status shouldBe HttpStatusCode.NotFound
                client.delete(path) { dpop("DELETE", path, kari) }.status shouldBe HttpStatusCode.NoContent
                client.delete(path) { dpop("DELETE", path, kari) }.status shouldBe HttpStatusCode.NotFound
                val bad = "/payees/not-a-uuid"
                client.delete(bad) { dpop("DELETE", bad, kari) }.status shouldBe HttpStatusCode.BadRequest
            }
        }
    })
