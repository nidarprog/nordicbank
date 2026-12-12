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
import io.mockk.mockk
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.CUSTOMER_DETAIL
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

class SupervisionRoutesTest :
    FunSpec({
        val tokens = TestTokens()
        val kari = UUID.randomUUID()
        val per = UUID.randomUUID()
        val anne = UUID.randomUUID()
        val settings = AppSettings(
            database = DatabaseSettings("unused", "unused", "unused", 1, false),
            jwt = JwtSettings(tokens.issuer, "unused", tokens.audience),
            publicBaseUrl = "http://localhost:8081",
            redis = RedisConnection("unused"),
            kafka = KafkaConnection("unused"),
        )

        suspend fun FakeAuditLog.someActivity() {
            record(AuditEvent(Requester(kari, "customer-portal", null), AuditActions.PAYMENT, Outcomes.DONE))
            val viewed = mapOf(CUSTOMER_DETAIL to kari.toString(), "what" to "accounts")
            record(
                AuditEvent(
                    Requester(per, "support-portal", null),
                    AuditActions.SUPPORT_DATA_VIEWED,
                    Outcomes.DONE,
                    viewed,
                ),
            )
            record(
                AuditEvent(Requester(UUID.randomUUID(), "customer-portal", null), AuditActions.PAYMENT, Outcomes.DONE),
            )
        }

        fun withApp(audit: FakeAuditLog, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
            val repositories =
                Repositories(mockk(), mockk(), FakePaymentLimits(), mockk(), audit, FakePayees(), mockk())
            application { accountModule(settings, tokens.jwkProvider, repositories, InMemoryReplayCache()) }
            block()
        }

        fun HttpRequestBuilder.dpop(
            path: String,
            roles: List<String> = listOf("auditor"),
            client: String = "support-portal",
            acr: String? = "mfa",
        ) {
            val key = DpopKey()
            val token = tokens.token(anne, roles, dpopThumbprint = key.thumbprint, client = client, acr = acr)
            header(HttpHeaders.Authorization, "DPoP $token")
            header("DPoP", key.proof("GET", "http://localhost:8081$path", token))
        }

        test("supervision reads the whole log with hashes, or only what is about one person, and the read is logged") {
            val audit = FakeAuditLog().apply { someActivity() }
            withApp(audit) {
                val all = client.get("/audit") { dpop("/audit") }
                all.status shouldBe HttpStatusCode.OK
                all.bodyAsText() shouldContain """"hash":"""

                val aboutKari = client.get("/audit?person=$kari") { dpop("/audit") }.bodyAsText()
                aboutKari shouldContain AuditActions.SUPPORT_DATA_VIEWED
                aboutKari.split(""""id":""").size - 1 shouldBe 2

                audit.events.filter { it.action == AuditActions.AUDIT_LOG_READ }.map { it.details } shouldBe
                    listOf(emptyMap(), mapOf("person" to kari.toString()))
            }
        }

        test("supervision can check the chain and is told where it broke") {
            val audit = FakeAuditLog().apply { someActivity() }
            withApp(audit) {
                audit.entries[1] = audit.entries[1].copy(hash = "0".repeat(64))
                client.get("/audit/check") { dpop("/audit/check") }.bodyAsText() shouldBe
                    """{"status":"BROKEN","entries":3,"brokenAt":2}"""
            }
        }

        test("only supervision, only through the support app, only with a one-time code") {
            withApp(FakeAuditLog().apply { someActivity() }) {
                client.get("/audit") { dpop("/audit", roles = listOf("support")) }.status shouldBe
                    HttpStatusCode.Forbidden
                client.get("/audit") { dpop("/audit", roles = listOf("customer")) }.status shouldBe
                    HttpStatusCode.Forbidden
                client.get("/audit") { dpop("/audit", client = "customer-portal") }.status shouldBe
                    HttpStatusCode.Forbidden
                client.get("/audit") { dpop("/audit", acr = null) }.status shouldBe HttpStatusCode.Forbidden
                client.get("/audit?person=nope") { dpop("/audit") }.status shouldBe HttpStatusCode.BadRequest
            }
        }
    })
