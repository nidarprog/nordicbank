package no.nordicbank.account

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import no.nordicbank.account.payment.HistoryCursor
import no.nordicbank.account.payment.HistoryEntry
import no.nordicbank.account.payment.HistoryPage
import no.nordicbank.account.payment.PaymentHistoryRepository
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.security.JwtSettings
import no.nordicbank.security.dpop.DpopKey
import no.nordicbank.security.dpop.InMemoryReplayCache
import no.nordicbank.security.redis.RedisConnection
import no.nordicbank.security.testing.TestTokens
import no.nordicbank.service.DatabaseSettings
import java.time.Instant
import java.util.UUID

class HistoryRoutesTest :
    FunSpec({
        val tokens = TestTokens()
        val kari = UUID.randomUUID()
        val iban = "NO0300000000011"
        val settings = AppSettings(
            database = DatabaseSettings("unused", "unused", "unused", 1, false),
            jwt = JwtSettings(tokens.issuer, "unused", tokens.audience),
            publicBaseUrl = "http://localhost:8081",
            redis = RedisConnection("unused"),
            kafka = KafkaConnection("unused"),
        )
        val entry = HistoryEntry(
            UUID.fromString("0b6f7a3e-1c2d-4e5f-8a9b-0c1d2e3f4a5b"),
            incoming = true,
            counterpartIban = "NO0300000000033",
            amountMinor = 25000,
            currency = "NOK",
            message = "Middag",
            createdAt = Instant.parse("2026-12-04T10:15:30.123456Z"),
        )

        fun withApp(history: PaymentHistoryRepository, block: suspend ApplicationTestBuilder.() -> Unit) =
            testApplication {
                val repositories = Repositories(
                    mockk(),
                    mockk(),
                    FakePaymentLimits(),
                    history,
                    FakeAuditLog(),
                    FakePayees(),
                    mockk(),
                )
                application { accountModule(settings, tokens.jwkProvider, repositories, InMemoryReplayCache()) }
                block()
            }

        fun HttpRequestBuilder.dpop(path: String, roles: List<String> = listOf("customer")) {
            val key = DpopKey()
            // No payments scope: reading the history doesn't need it.
            val token = tokens.token(kari, roles = roles, dpopThumbprint = key.thumbprint, scope = "openid")
            header(HttpHeaders.Authorization, "DPoP $token")
            header("DPoP", key.proof("GET", "http://localhost:8081$path", token))
        }

        test("the customer gets the history of their own account, with a cursor for the next page") {
            val history = mockk<PaymentHistoryRepository>()
            val cursor = HistoryCursor(entry.createdAt, entry.id)
            coEvery { history.history(kari, iban, null, 20) } returns HistoryPage(listOf(entry), cursor)
            withApp(history) {
                val path = "/accounts/$iban/payments"
                val response = client.get(path) { dpop(path) }
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldBe
                    """{"payments":[{"id":"${entry.id}","direction":"IN","counterpartIban":"NO0300000000033",""" +
                    """"amount":{"amount":"250.00","currency":"NOK"},"message":"Middag",""" +
                    """"createdAt":"2026-12-04T10:15:30.123456Z"}],"next":"${cursor.encode()}"}"""
            }
        }

        test("the cursor and limit from the query are passed on") {
            val history = mockk<PaymentHistoryRepository>()
            val cursor = HistoryCursor(entry.createdAt, entry.id)
            coEvery { history.history(kari, iban, cursor, 5) } returns HistoryPage(emptyList(), null)
            withApp(history) {
                val path = "/accounts/$iban/payments"
                val response = client.get("$path?limit=5&before=${cursor.encode()}") { dpop(path) }
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldBe """{"payments":[],"next":null}"""
            }
        }

        test("an account that isn't the customer's answers 404") {
            val history = mockk<PaymentHistoryRepository>()
            coEvery { history.history(any(), any(), any(), any()) } returns null
            withApp(history) {
                val path = "/accounts/NO0300000000033/payments"
                val response = client.get(path) { dpop(path) }
                response.status shouldBe HttpStatusCode.NotFound
                response.bodyAsText() shouldContain "account_not_found"
            }
        }

        test("bad account number, limit or cursor is refused before the database is asked") {
            val history = mockk<PaymentHistoryRepository>()
            withApp(history) {
                listOf(
                    "/accounts/not-an-iban/payments",
                    "/accounts/$iban/payments?limit=0",
                    "/accounts/$iban/payments?limit=101",
                    "/accounts/$iban/payments?limit=ten",
                    "/accounts/$iban/payments?before=nonsense",
                ).forEach { url ->
                    val response = client.get(url) { dpop(url.substringBefore("?")) }
                    response.status shouldBe HttpStatusCode.BadRequest
                }
            }
            coVerify(exactly = 0) { history.history(any(), any(), any(), any()) }
        }

        test("only customers can read a history") {
            val history = mockk<PaymentHistoryRepository>()
            withApp(history) {
                val path = "/accounts/$iban/payments"
                client.get(path) { dpop(path, roles = listOf("fintech-partner")) }.status shouldBe
                    HttpStatusCode.Forbidden
                client.get(path).status shouldBe HttpStatusCode.Unauthorized
            }
            coVerify(exactly = 0) { history.history(any(), any(), any(), any()) }
        }

        test("a cursor survives the trip as text") {
            val cursor = HistoryCursor(entry.createdAt, entry.id)
            HistoryCursor.decode(cursor.encode()) shouldBe cursor
            HistoryCursor.decode("") shouldBe null
        }
    })
