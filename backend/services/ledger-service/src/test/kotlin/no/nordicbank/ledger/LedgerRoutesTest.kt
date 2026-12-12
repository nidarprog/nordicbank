package no.nordicbank.ledger

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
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
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.ledger.reconcile.Mismatch
import no.nordicbank.ledger.reconcile.ReconciliationRun
import no.nordicbank.ledger.reconcile.ReconciliationSettings
import no.nordicbank.security.JwtSettings
import no.nordicbank.security.dpop.DpopKey
import no.nordicbank.security.dpop.InMemoryReplayCache
import no.nordicbank.security.redis.RedisConnection
import no.nordicbank.security.testing.TestTokens
import no.nordicbank.service.DatabaseSettings
import java.time.Duration
import java.time.Instant
import java.util.UUID

class LedgerRoutesTest :
    FunSpec({
        val tokens = TestTokens(audience = "ledger-service")
        val kari = UUID.randomUUID()
        val accountId = UUID.randomUUID()
        val repository = mockk<LedgerRepository>()
        coEvery { repository.balances(kari) } returns
            listOf(AccountBalance(accountId, "NO0300000000011", "NOK", 2425075))
        coEvery { repository.balances(neq(kari)) } returns emptyList()
        coEvery { repository.isHealthy() } returns true

        val settings = AppSettings(
            database = DatabaseSettings("unused", "unused", "unused", 1, false),
            jwt = JwtSettings(tokens.issuer, "unused", "ledger-service"),
            publicBaseUrl = "http://localhost:8082",
            redis = RedisConnection("unused"),
            kafka = KafkaSettings(KafkaConnection("unused"), "unused"),
            reconciliation = ReconciliationSettings("unused", "unused", "unused", "unused", "unused", Duration.ZERO),
        )
        val reconciliations = FakeReconciliations()

        fun withApp(consumerAlive: Boolean = true, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
            application {
                val backends = Backends(repository, reconciliations, """{"keys":[]}""")
                ledgerModule(settings, tokens.jwkProvider, backends, InMemoryReplayCache()) { consumerAlive }
            }
            block()
        }

        fun HttpRequestBuilder.dpop(subject: UUID, audience: String = "ledger-service") {
            val key = DpopKey()
            val token = tokens.token(subject, audience = audience, dpopThumbprint = key.thumbprint)
            header(HttpHeaders.Authorization, "DPoP $token")
            header("DPoP", key.proof("GET", "http://localhost:8082/ledger/accounts", token))
        }

        test("customer sees balances computed by the ledger") {
            withApp {
                val response = client.get("/ledger/accounts") { dpop(kari) }
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldBe
                    """[{"accountId":"$accountId","iban":"NO0300000000011",""" +
                    """"balance":{"amount":"24250.75","currency":"NOK"}}]"""
            }
        }

        test("only the caller's own accounts are returned") {
            withApp { client.get("/ledger/accounts") { dpop(UUID.randomUUID()) }.bodyAsText() shouldBe "[]" }
        }

        test("token for another service is refused") {
            withApp {
                client.get("/ledger/accounts") { dpop(kari, audience = "account-service") }.status shouldBe
                    HttpStatusCode.Unauthorized
            }
        }

        test("not ready when the consumer thread has stopped") {
            withApp(consumerAlive = false) {
                client.get("/health/ready").status shouldBe HttpStatusCode.ServiceUnavailable
            }
        }

        test("the reconciliation status says whether the books agree, without naming accounts") {
            withApp {
                reconciliations.runs.clear()
                client.get("/health/reconciliation").bodyAsText() shouldBe
                    """{"status":"NOT_RUN","checkedAt":null,"accounts":0,"mismatches":0}"""

                val at = Instant.parse("2026-12-05T22:00:00Z")
                reconciliations.runs += ReconciliationRun(at, 3, emptyList())
                client.get("/health/reconciliation").bodyAsText() shouldBe
                    """{"status":"OK","checkedAt":"2026-12-05T22:00:00Z","accounts":3,"mismatches":0}"""

                val mismatch = Mismatch(accountId, "NO0300000000011", 1, 2)
                reconciliations.runs += ReconciliationRun(at, 3, listOf(mismatch))
                val body = client.get("/health/reconciliation").bodyAsText()
                body shouldBe
                    """{"status":"MISMATCH","checkedAt":"2026-12-05T22:00:00Z","accounts":3,"mismatches":1}"""
                body shouldNotContain "NO0300000000011"
            }
        }

        test("the ledger's public key is published for Keycloak") {
            withApp {
                val response = client.get("/.well-known/jwks.json")
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldBe """{"keys":[]}"""
            }
        }
    })
