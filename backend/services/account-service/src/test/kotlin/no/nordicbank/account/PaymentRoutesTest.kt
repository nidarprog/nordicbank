package no.nordicbank.account

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.HttpRequestBuilder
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
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.Outcomes
import no.nordicbank.account.payment.Payment
import no.nordicbank.account.payment.PaymentCommand
import no.nordicbank.account.payment.PaymentRepository
import no.nordicbank.account.payment.PaymentResult
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.security.JwtSettings
import no.nordicbank.security.dpop.DpopKey
import no.nordicbank.security.dpop.InMemoryReplayCache
import no.nordicbank.security.redis.RedisConnection
import no.nordicbank.security.testing.TestTokens
import no.nordicbank.service.DatabaseSettings
import java.time.Instant
import java.util.UUID

class PaymentRoutesTest :
    FunSpec({
        val tokens = TestTokens()
        val kari = UUID.randomUUID()
        val key = "3c1f0f0e-6b8a-4c1e-9f61-1a2b3c4d5e6f"
        val body = """{"fromIban":"NO0300000000011","toIban":"NO0300000000033","amount":"250.00","currency":"NOK"}"""
        val payment = Payment(
            UUID.randomUUID(),
            "NO0300000000011",
            "NO0300000000033",
            25000,
            "NOK",
            null,
            Instant.parse("2026-12-04T10:15:30Z"),
        )

        val settings = AppSettings(
            database = DatabaseSettings("unused", "unused", "unused", 1, false),
            jwt = JwtSettings(tokens.issuer, "unused", tokens.audience),
            publicBaseUrl = "http://localhost:8081",
            redis = RedisConnection("unused"),
            kafka = KafkaConnection("unused"),
        )

        fun withApp(
            payments: PaymentRepository,
            limits: FakePaymentLimits = FakePaymentLimits(),
            audit: FakeAuditLog = FakeAuditLog(),
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            val repositories = Repositories(mockk(), payments, limits, mockk(), audit, FakePayees(), mockk())
            application { accountModule(settings, tokens.jwkProvider, repositories, InMemoryReplayCache()) }
            block()
        }

        fun HttpRequestBuilder.dpop(
            scope: String? = "openid payments",
            roles: List<String> = listOf("customer"),
            loggedInAt: Instant = Instant.now(),
        ) {
            val dpopKey = DpopKey()
            val token = tokens.token(
                kari,
                roles = roles,
                dpopThumbprint = dpopKey.thumbprint,
                scope = scope,
                authTime = loggedInAt,
                client = "customer-portal",
            )
            header(HttpHeaders.Authorization, "DPoP $token")
            header("DPoP", dpopKey.proof("POST", "http://localhost:8081/payments", token))
        }

        fun HttpRequestBuilder.payment(idempotencyKey: String? = key, json: String = body) {
            if (idempotencyKey != null) header("Idempotency-Key", idempotencyKey)
            contentType(ContentType.Application.Json)
            setBody(json)
        }

        test("payment is made for the token's subject and answered with 201") {
            val payments = mockk<PaymentRepository>()
            val command = slot<PaymentCommand>()
            coEvery { payments.pay(capture(command)) } returns PaymentResult.Created(payment)
            withApp(payments) {
                val response = client.post("/payments") {
                    dpop()
                    payment()
                }
                response.status shouldBe HttpStatusCode.Created
                response.headers[HttpHeaders.Location] shouldBe "/payments/${payment.id}"
                response.bodyAsText() shouldContain """"amount":{"amount":"250.00","currency":"NOK"}"""
                command.captured.ownerId shouldBe kari
                command.captured.amountMinor shouldBe 25000
                command.captured.idempotencyKey shouldBe key
                // So the payment's audit entry says who and through which app.
                command.captured.clientId shouldBe "customer-portal"
                command.captured.requestId.shouldNotBeNull()
            }
        }

        test("a large payment with an old login asks for a new login and is not made") {
            val payments = mockk<PaymentRepository>()
            val audit = FakeAuditLog()
            withApp(payments, audit = audit) {
                val response = client.post("/payments") {
                    dpop(loggedInAt = Instant.now().minusSeconds(600))
                    payment(json = body.replace("250.00", "15000.00"))
                }
                response.status shouldBe HttpStatusCode.Unauthorized
                response.bodyAsText() shouldBe """{"error":"insufficient_user_authentication"}"""
                response.headers[HttpHeaders.WWWAuthenticate].orEmpty() shouldContain """max_age="300""""
            }
            coVerify(exactly = 0) { payments.pay(any()) }
            val event = audit.events.single()
            event.requester.id shouldBe kari
            event.requester.clientId shouldBe "customer-portal"
            event.action shouldBe AuditActions.PAYMENT
            event.outcome shouldBe Outcomes.NEEDS_LOGIN
            event.details["amount"] shouldBe "15000.00"
        }

        test("a small payment doesn't need a recent login, a large one right after login goes through") {
            val payments = mockk<PaymentRepository>()
            coEvery { payments.pay(any()) } returns PaymentResult.Created(payment)
            withApp(payments) {
                client.post("/payments") {
                    dpop(loggedInAt = Instant.now().minusSeconds(3600))
                    payment()
                }.status shouldBe HttpStatusCode.Created
                client.post("/payments") {
                    dpop(loggedInAt = Instant.now().minusSeconds(30))
                    payment("9d8c7b6a-5f4e-4d3c-8b2a-1f0e9d8c7b6a", body.replace("250.00", "15000.00"))
                }.status shouldBe HttpStatusCode.Created
            }
        }

        test("with a lower limit of their own, a small payment also needs a recent login") {
            val payments = mockk<PaymentRepository>()
            coEvery { payments.pay(any()) } returns PaymentResult.Created(payment)
            val limits = FakePaymentLimits().apply { saved[kari] = 100_00 }
            withApp(payments, limits) {
                client.post("/payments") {
                    dpop(loggedInAt = Instant.now().minusSeconds(600))
                    payment()
                }.status shouldBe HttpStatusCode.Unauthorized
                client.post("/payments") {
                    dpop(loggedInAt = Instant.now().minusSeconds(600))
                    payment(json = body.replace("250.00", "100.00"))
                }.status shouldBe HttpStatusCode.Created
            }
            coVerify(exactly = 1) { payments.pay(any()) }
        }

        test("a replay gets the first result back and says so") {
            val payments = mockk<PaymentRepository>()
            coEvery { payments.pay(any()) } returns PaymentResult.Replayed(payment)
            withApp(payments) {
                val response = client.post("/payments") {
                    dpop()
                    payment()
                }
                response.status shouldBe HttpStatusCode.Created
                response.headers["Idempotent-Replayed"] shouldBe "true"
                response.bodyAsText() shouldContain payment.id.toString()
            }
        }

        test("rejections are mapped to status and error code") {
            val cases = mapOf(
                PaymentResult.AccountNotFound to (HttpStatusCode.NotFound to "account_not_found"),
                PaymentResult.InsufficientFunds to (HttpStatusCode.UnprocessableEntity to "insufficient_funds"),
                PaymentResult.IdempotencyKeyReused to (HttpStatusCode.UnprocessableEntity to "idempotency_key_reused"),
            )
            cases.forEach { (result, expected) ->
                val payments = mockk<PaymentRepository>()
                coEvery { payments.pay(any()) } returns result
                withApp(payments) {
                    val response = client.post("/payments") {
                        dpop()
                        payment()
                    }
                    response.status shouldBe expected.first
                    response.bodyAsText() shouldBe """{"error":"${expected.second}"}"""
                }
            }
        }

        test("token without the payments scope gets 403 and nothing is paid") {
            val payments = mockk<PaymentRepository>()
            withApp(payments) {
                val response = client.post("/payments") {
                    dpop(scope = "openid")
                    payment()
                }
                response.status shouldBe HttpStatusCode.Forbidden
                response.bodyAsText() shouldContain "insufficient_scope"
            }
            coVerify(exactly = 0) { payments.pay(any()) }
        }

        test("missing or malformed Idempotency-Key is refused") {
            val payments = mockk<PaymentRepository>()
            withApp(payments) {
                listOf(null, "short", "has spaces in it 1234", "x".repeat(65)).forEach { badKey ->
                    val response = client.post("/payments") {
                        dpop()
                        payment(idempotencyKey = badKey)
                    }
                    response.status shouldBe HttpStatusCode.BadRequest
                    response.bodyAsText() shouldContain "invalid_idempotency_key"
                }
            }
            coVerify(exactly = 0) { payments.pay(any()) }
        }

        test("invalid body is refused before anything is paid") {
            val payments = mockk<PaymentRepository>()
            withApp(payments) {
                listOf(
                    "not json",
                    """{"fromIban":"NO0300000000011"}""",
                    body.replace("250.00", "-250.00"),
                    body.replace("250.00", "250.001"),
                ).forEach { json ->
                    val response = client.post("/payments") {
                        dpop()
                        payment(json = json)
                    }
                    response.status shouldBe HttpStatusCode.BadRequest
                }
            }
            coVerify(exactly = 0) { payments.pay(any()) }
        }

        test("payments need authentication") {
            withApp(mockk()) {
                client.post("/payments") { payment() }.status shouldBe HttpStatusCode.Unauthorized
            }
        }
    })
