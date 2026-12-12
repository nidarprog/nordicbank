package no.nordicbank.account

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
import io.mockk.mockk
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.Outcomes
import no.nordicbank.account.audit.Requester
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.security.JwtSettings
import no.nordicbank.security.dpop.DpopKey
import no.nordicbank.security.dpop.InMemoryReplayCache
import no.nordicbank.security.redis.RedisConnection
import no.nordicbank.security.testing.TestTokens
import no.nordicbank.service.DatabaseSettings
import java.util.UUID

class ActivityRoutesTest :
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

        fun withApp(audit: FakeAuditLog, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
            val repositories =
                Repositories(mockk(), mockk(), FakePaymentLimits(), mockk(), audit, FakePayees(), mockk())
            application { accountModule(settings, tokens.jwkProvider, repositories, InMemoryReplayCache()) }
            block()
        }

        fun HttpRequestBuilder.dpop(subject: UUID, client: String = "customer-portal") {
            val key = DpopKey()
            val token = tokens.token(subject, dpopThumbprint = key.thumbprint, client = client)
            header(HttpHeaders.Authorization, "DPoP $token")
            header("DPoP", key.proof("GET", "http://localhost:8081/activity", token))
        }

        suspend fun FakeAuditLog.someActivity() {
            record(AuditEvent(Requester(kari, "customer-portal", null), AuditActions.PAYMENT, Outcomes.DONE))
            record(AuditEvent(Requester(ola, "customer-portal", null), AuditActions.PAYMENT, Outcomes.DONE))
            record(AuditEvent(Requester(kari, "fintech-simulator", null), AuditActions.PAYMENT, Outcomes.REFUSED))
        }

        test("the customer sees their own activity, newest first, with the client it came through") {
            val audit = FakeAuditLog().apply { someActivity() }
            withApp(audit) {
                val response = client.get("/activity") { dpop(kari) }
                response.status shouldBe HttpStatusCode.OK
                val body = response.bodyAsText()
                body shouldBe """[{"at":"2026-12-07T10:00:03Z","action":"payment","outcome":"refused",""" +
                    """"client":"fintech-simulator","details":{}},""" +
                    """{"at":"2026-12-07T10:00:01Z","action":"payment","outcome":"done",""" +
                    """"client":"customer-portal","details":{}}]"""
                body shouldNotContain "hash"
            }
        }

        test("only the bank's own app may show the activity log") {
            withApp(FakeAuditLog()) {
                val response = client.get("/activity") { dpop(kari, client = "fintech-simulator") }
                response.status shouldBe HttpStatusCode.Forbidden
                response.bodyAsText() shouldBe """{"error":"access_denied"}"""
            }
        }

        test("the audit status says whether the chain holds, without any entries") {
            val audit = FakeAuditLog().apply { someActivity() }
            withApp(audit) {
                client.get("/health/audit").bodyAsText() shouldBe """{"status":"OK","entries":3}"""
                audit.entries[1] = audit.entries[1].copy(hash = "0".repeat(64))
                client.get("/health/audit").bodyAsText() shouldBe """{"status":"BROKEN","entries":3}"""
            }
        }
    })
