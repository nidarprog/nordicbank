package no.nordicbank.account

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.mockk
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.Outcomes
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
import java.time.Duration
import java.time.Instant
import java.util.UUID

class SupportRoutesTest :
    FunSpec({
        val tokens = TestTokens()
        val kari = UUID.randomUUID()
        val per = UUID.randomUUID()
        val brukskonto = Account(UUID.randomUUID(), "NO0300000000011", "Brukskonto", "NOK", 2450075)
        val accounts = mockk<AccountRepository>()
        coEvery { accounts.findByOwner(kari) } returns listOf(brukskonto)
        coEvery { accounts.findByOwner(per) } returns emptyList()
        val history = mockk<PaymentHistoryRepository>()
        coEvery { history.history(kari, brukskonto.iban, null, any()) } returns HistoryPage(
            listOf(
                HistoryEntry(UUID.randomUUID(), false, "NO0300000000033", 12500, "NOK", "Husleie", Instant.now()),
            ),
            null,
        )
        val settings = AppSettings(
            database = DatabaseSettings("unused", "unused", "unused", 1, false),
            jwt = JwtSettings(tokens.issuer, "unused", tokens.audience),
            publicBaseUrl = "http://localhost:8081",
            redis = RedisConnection("unused"),
            kafka = KafkaConnection("unused"),
        )
        val requestJson = """{"iban":"NO0300000000011","reason":"Kunden ringte om en betaling","caseRef":"SAK-1001"}"""

        class World(val support: FakeSupportAccess = FakeSupportAccess(mapOf(brukskonto.iban to kari))) {
            val audit = FakeAuditLog()
        }

        fun withApp(world: World, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
            val repositories =
                Repositories(accounts, mockk(), FakePaymentLimits(), history, world.audit, FakePayees(), world.support)
            application { accountModule(settings, tokens.jwkProvider, repositories, InMemoryReplayCache()) }
            block()
        }

        @Suppress("LongParameterList")
        fun HttpRequestBuilder.dpop(
            method: String,
            path: String,
            subject: UUID,
            roles: List<String>,
            client: String,
            authTime: Instant = Instant.now(),
            acr: String? = null,
        ) {
            val key = DpopKey()
            val token = tokens.token(
                subject,
                roles,
                dpopThumbprint = key.thumbprint,
                client = client,
                authTime = authTime,
                acr = acr,
            )
            header(HttpHeaders.Authorization, "DPoP $token")
            header("DPoP", key.proof(method, "http://localhost:8081$path", token))
        }

        fun HttpRequestBuilder.staff(
            method: String,
            path: String,
            client: String = "support-portal",
            acr: String? = "mfa",
        ) = dpop(method, path, per, listOf("support"), client, acr = acr)

        fun HttpRequestBuilder.customer(
            method: String,
            path: String,
            client: String = "customer-portal",
            authTime: Instant = Instant.now(),
        ) = dpop(method, path, kari, listOf("customer"), client, authTime)

        suspend fun ApplicationTestBuilder.ask(
            json: String = requestJson,
            client: String = "support-portal",
        ): HttpResponse = this.client.post("/support/access") {
            staff("POST", "/support/access", client)
            contentType(ContentType.Application.Json)
            setBody(json)
        }

        suspend fun ApplicationTestBuilder.answer(id: UUID, what: String, authTime: Instant = Instant.now()) =
            client.post("/support-requests/$id/$what") {
                customer("POST", "/support-requests/$id/$what", authTime = authTime)
            }

        suspend fun ApplicationTestBuilder.accountsAs(id: UUID) =
            client.get("/support/access/$id/accounts") { staff("GET", "/support/access/$id/accounts") }

        test("support sees nothing until the customer says yes, and trying is logged") {
            val world = World()
            withApp(world) {
                ask().status shouldBe HttpStatusCode.Created
                val id = world.support.all.single().id
                val before = accountsAs(id)
                before.status shouldBe HttpStatusCode.Forbidden
                before.bodyAsText() shouldBe """{"error":"no_access"}"""
                world.audit.events.single().let {
                    it.action shouldBe AuditActions.SUPPORT_DATA_VIEWED
                    it.outcome shouldBe Outcomes.REFUSED
                }
            }
        }

        test("after a yes support sees the accounts with the numbers cut down, and payments without messages") {
            val world = World()
            withApp(world) {
                ask()
                val id = world.support.all.single().id
                answer(id, "grant").status shouldBe HttpStatusCode.OK

                val list = accountsAs(id)
                list.status shouldBe HttpStatusCode.OK
                list.bodyAsText() shouldBe
                    """[{"id":"${brukskonto.id}","iban":"***********0011","name":"Brukskonto",""" +
                    """"balance":{"amount":"24500.75","currency":"NOK"}}]"""

                val path = "/support/access/$id/accounts/${brukskonto.id}/payments"
                val payments = client.get(path) { staff("GET", path) }.bodyAsText()
                payments shouldContain """"counterpartIban":"***********0033""""
                payments shouldContain """"message":null"""
                payments shouldNotContain "Husleie"
            }
        }

        test("the customer sees in their activity what support looked at") {
            val world = World()
            withApp(world) {
                ask()
                val id = world.support.all.single().id
                answer(id, "grant")
                accountsAs(id)
                val activity = client.get("/activity") { customer("GET", "/activity") }.bodyAsText()
                activity shouldContain """"action":"support_data_viewed""""
                activity shouldContain """"what":"accounts""""
            }
        }

        test("saying yes needs a recent login, saying no doesn't") {
            val world = World()
            withApp(world) {
                ask()
                val id = world.support.all.single().id
                val old = Instant.now().minus(Duration.ofMinutes(30))
                answer(id, "grant", authTime = old).status shouldBe HttpStatusCode.Unauthorized
                answer(id, "deny", authTime = old).status shouldBe HttpStatusCode.OK
                answer(id, "grant").status shouldBe HttpStatusCode.Conflict
                accountsAs(id).status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("when the customer ends it, or it runs out, support sees nothing again") {
            val world = World()
            withApp(world) {
                ask()
                val first = world.support.all.single().id
                answer(first, "grant")
                client.post("/support-requests/$first/end") { customer("POST", "/support-requests/$first/end") }
                    .status shouldBe HttpStatusCode.OK
                accountsAs(first).status shouldBe HttpStatusCode.Forbidden

                ask().status shouldBe HttpStatusCode.Created
                val second = world.support.all.last().id
                answer(second, "grant")
                accountsAs(second).status shouldBe HttpStatusCode.OK
                world.support.now = world.support.now.plus(Duration.ofMinutes(31))
                accountsAs(second).status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("support can end it too, and can't have two open for the same customer") {
            val world = World()
            withApp(world) {
                ask()
                ask().status shouldBe HttpStatusCode.Conflict
                val id = world.support.all.single().id
                client.delete("/support/access/$id") { staff("DELETE", "/support/access/$id") }.status shouldBe
                    HttpStatusCode.OK
                ask().status shouldBe HttpStatusCode.Created
            }
        }

        test("an unknown account number and support's own account get the same answer") {
            val world = World(FakeSupportAccess(mapOf("NO0300000000011" to kari, "NO0300000000099" to per)))
            withApp(world) {
                val unknown = ask(requestJson.replace("NO0300000000011", "NO0300000000077"))
                val own = ask(requestJson.replace("NO0300000000011", "NO0300000000099"))
                unknown.status shouldBe HttpStatusCode.UnprocessableEntity
                own.bodyAsText() shouldBe unknown.bodyAsText()
            }
        }

        test("a request needs a real reason and a case number") {
            withApp(World()) {
                ask(requestJson.replace("Kunden ringte om en betaling", "hei")).status shouldBe
                    HttpStatusCode.BadRequest
                ask(requestJson.replace("SAK-1001", "sak 1")).status shouldBe HttpStatusCode.BadRequest
            }
        }

        test("support only through the support app, and only with the support role") {
            val world = World()
            withApp(world) {
                ask(client = "customer-portal").status shouldBe HttpStatusCode.Forbidden
                val asCustomer = client.post("/support/access") {
                    customer("POST", "/support/access")
                    contentType(ContentType.Application.Json)
                    setBody(requestJson)
                }
                asCustomer.status shouldBe HttpStatusCode.Forbidden
                world.support.all shouldBe emptyList()
            }
        }

        test("support without a one-time code at login gets nothing") {
            val world = World()
            withApp(world) {
                val response = client.get("/support/access") { staff("GET", "/support/access", acr = "password") }
                response.status shouldBe HttpStatusCode.Forbidden
                response.bodyAsText() shouldBe """{"error":"mfa_required"}"""
            }
        }

        test("only the bank's own app can answer for the customer, and support can't answer for them") {
            val world = World()
            withApp(world) {
                ask()
                val id = world.support.all.single().id
                val path = "/support-requests/$id/grant"
                client.post(path) { customer("POST", path, client = "fintech-simulator") }.status shouldBe
                    HttpStatusCode.Forbidden
                client.post(path) { staff("POST", path) }.status shouldBe HttpStatusCode.Forbidden
                val list = client.get("/support-requests") { customer("GET", "/support-requests") }
                list.bodyAsText() shouldContain """"status":"requested""""
                world.support.all.map { it.stored.name } shouldContainExactly listOf("REQUESTED")
            }
        }
    })
