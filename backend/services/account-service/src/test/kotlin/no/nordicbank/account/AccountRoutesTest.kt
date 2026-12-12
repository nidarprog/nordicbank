package no.nordicbank.account

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.mockk
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.security.JwtSettings
import no.nordicbank.security.dpop.DpopKey
import no.nordicbank.security.dpop.InMemoryReplayCache
import no.nordicbank.security.redis.RedisConnection
import no.nordicbank.security.testing.TestTokens
import no.nordicbank.service.DatabaseSettings
import java.util.UUID

class AccountRoutesTest :
    FunSpec({
        val tokens = TestTokens()
        val kari = UUID.randomUUID()
        val ola = UUID.randomUUID()
        val repository = mockk<AccountRepository>()
        coEvery { repository.findByOwner(kari) } returns listOf(
            Account(UUID.randomUUID(), "NO0300000000011", "Brukskonto", "NOK", 2450075),
        )
        coEvery { repository.findByOwner(ola) } returns emptyList()
        coEvery { repository.all() } returns listOf(
            Account(UUID.randomUUID(), "NO0300000000011", "Brukskonto", "NOK", 2450075),
            Account(UUID.randomUUID(), "NO0300000000033", "Brukskonto", "NOK", 50000),
        )
        coEvery { repository.isHealthy() } returns true

        val settings = AppSettings(
            database = DatabaseSettings("unused", "unused", "unused", 1, false),
            jwt = JwtSettings(tokens.issuer, "unused", tokens.audience),
            publicBaseUrl = "http://localhost:8081",
            redis = RedisConnection("unused"),
            kafka = KafkaConnection("unused"),
        )

        val audit = FakeAuditLog()

        fun withApp(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
            val repositories =
                Repositories(repository, mockk(), FakePaymentLimits(), mockk(), audit, FakePayees(), mockk())
            application { accountModule(settings, tokens.jwkProvider, repositories, InMemoryReplayCache()) }
            block()
        }

        fun HttpRequestBuilder.dpop(
            subject: UUID,
            roles: List<String> = listOf("customer"),
            path: String = "/accounts",
        ) {
            val key = DpopKey()
            val token = tokens.token(subject, roles = roles, dpopThumbprint = key.thumbprint)
            header(HttpHeaders.Authorization, "DPoP $token")
            header("DPoP", key.proof("GET", "http://localhost:8081$path", token))
        }

        test("customer sees own accounts with balance as exact decimal string") {
            withApp {
                val response = client.get("/accounts") { dpop(kari) }
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldContain """"amount":"24500.75""""
            }
        }

        test("accounts are looked up by token subject, never another customer's") {
            withApp {
                val response = client.get("/accounts") { dpop(ola) }
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldBe "[]"
            }
        }

        test("accounts require authentication") {
            withApp { client.get("/accounts").status shouldBe HttpStatusCode.Unauthorized }
        }

        test("plain bearer tokens are not accepted") {
            withApp {
                client.get("/accounts") {
                    header(HttpHeaders.Authorization, "Bearer ${tokens.token(kari)}")
                }.status shouldBe HttpStatusCode.Unauthorized
            }
        }

        test("accounts require the customer role") {
            withApp {
                client.get("/accounts") { dpop(kari, roles = listOf("fintech-partner")) }.status shouldBe
                    HttpStatusCode.Forbidden
            }
        }

        test("the ledger's service account gets every balance, and nothing about the owners") {
            val ledger = UUID.randomUUID()
            withApp {
                val response = client.get("/internal/balances") {
                    dpop(ledger, roles = listOf("reconciler"), path = "/internal/balances")
                }
                response.status shouldBe HttpStatusCode.OK
                val body = response.bodyAsText()
                body shouldContain """"iban":"NO0300000000011","balance":{"amount":"24500.75","currency":"NOK"}"""
                body shouldContain """"iban":"NO0300000000033","balance":{"amount":"500.00","currency":"NOK"}"""
                body shouldNotContain "Brukskonto"
            }
            // Reading everyone's balance is audited every time, with how many accounts it got.
            val read = audit.events.last()
            read.requester.id shouldBe ledger
            read.action shouldBe AuditActions.ALL_BALANCES_READ
            read.details shouldBe mapOf("accounts" to "2")
        }

        test("customers and fintech clients can't read every balance") {
            withApp {
                listOf("customer", "fintech-partner").forEach { role ->
                    client.get("/internal/balances") {
                        dpop(kari, roles = listOf(role), path = "/internal/balances")
                    }.status shouldBe HttpStatusCode.Forbidden
                }
                client.get("/internal/balances").status shouldBe HttpStatusCode.Unauthorized
            }
        }

        test("health endpoints are public and responses carry security headers") {
            withApp {
                val response = client.get("/health/ready")
                response.status shouldBe HttpStatusCode.OK
                response.headers["X-Content-Type-Options"] shouldBe "nosniff"
                response.headers["Cache-Control"] shouldBe "no-store"
                response.headers[HttpHeaders.XRequestId].orEmpty().length shouldBe 36
            }
        }

        test("unsafe request ids from clients are replaced") {
            withApp {
                val response = client.get("/health/live") {
                    header(HttpHeaders.XRequestId, "<script>Injected</script>")
                }
                response.headers[HttpHeaders.XRequestId].orEmpty() shouldNotContain "Injected"
            }
        }
    })
