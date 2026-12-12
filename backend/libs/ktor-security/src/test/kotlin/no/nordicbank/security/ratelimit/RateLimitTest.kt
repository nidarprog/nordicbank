package no.nordicbank.security.ratelimit

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.lettuce.core.RedisCommandExecutionException
import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import no.nordicbank.security.DpopConfig
import no.nordicbank.security.JwtSettings
import no.nordicbank.security.KEYCLOAK_AUTH
import no.nordicbank.security.dpop.DpopKey
import no.nordicbank.security.dpop.DpopVerifier
import no.nordicbank.security.dpop.InMemoryReplayCache
import no.nordicbank.security.installJwtAuthentication
import no.nordicbank.security.redis.RedisConnection
import no.nordicbank.security.testing.RedisWithUsers
import no.nordicbank.security.testing.TestTokens
import no.nordicbank.security.testing.dockerAvailable
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class RateLimitTest :
    FunSpec({
        val rule = RateRule("test", 2, Duration.ofMinutes(1))

        test("a key gets the rule's number of requests in a window, then waits for the next one") {
            val clock = MovingClock(Instant.parse("2026-01-01T10:00:15Z"))
            val limiter = InMemoryRateLimiter(clock)
            limiter.hit(rule, "kari").allowed shouldBe true
            limiter.hit(rule, "kari").allowed shouldBe true
            limiter.hit(rule, "ola").allowed shouldBe true
            limiter.hit(rule, "kari") shouldBe RateDecision(false, 45)

            clock.now = Instant.parse("2026-01-01T10:01:00Z")
            limiter.hit(rule, "kari").allowed shouldBe true
        }

        test("the plugin answers 429 before the route, and counts reads and writes apart") {
            val tokens = TestTokens()
            val baseUrl = "http://localhost:8081"
            val key = DpopKey()
            val token = tokens.token(subject = UUID.randomUUID(), dpopThumbprint = key.thumbprint)
            var handled = 0
            testApplication {
                application {
                    installJwtAuthentication(
                        JwtSettings(tokens.issuer, "unused", tokens.audience),
                        tokens.jwkProvider,
                        DpopConfig(DpopVerifier(InMemoryReplayCache()), baseUrl),
                    )
                    routing {
                        authenticate(KEYCLOAK_AUTH) {
                            install(SubjectRateLimit) {
                                settings = RateLimitSettings(readsPerMinute = 2, writesPerMinute = 1)
                            }
                            get("/thing") {
                                handled++
                                call.respondText("ok")
                            }
                            post("/thing") {
                                handled++
                                call.respondText("ok")
                            }
                        }
                    }
                }
                suspend fun read() = client.get("/thing") {
                    header(HttpHeaders.Authorization, "DPoP $token")
                    header("DPoP", key.proof("GET", "$baseUrl/thing", token))
                }
                suspend fun write() = client.post("/thing") {
                    header(HttpHeaders.Authorization, "DPoP $token")
                    header("DPoP", key.proof("POST", "$baseUrl/thing", token))
                }

                read().status shouldBe HttpStatusCode.OK
                read().status shouldBe HttpStatusCode.OK
                val refused = read()
                refused.status shouldBe HttpStatusCode.TooManyRequests
                refused.bodyAsText() shouldBe """{"error":"rate_limited"}"""
                (refused.headers[HttpHeaders.RetryAfter]!!.toInt() in 1..60) shouldBe true

                write().status shouldBe HttpStatusCode.OK
                write().status shouldBe HttpStatusCode.TooManyRequests
                handled shouldBe 3

                // Without a valid token it is a 401, not a 429.
                client.get("/thing").status shouldBe HttpStatusCode.Unauthorized
            }
        }

        test("each refused request is counted by rule") {
            GlobalOpenTelemetry.resetForTest()
            val reader = InMemoryMetricReader.create()
            val sdk = OpenTelemetrySdk.builder()
                .setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build())
                .buildAndRegisterGlobal()
            try {
                val limiter = InMemoryRateLimiter()
                testApplication {
                    routing {
                        get("/thing") { if (call.withinRateLimit(limiter, rule, "kari")) call.respondText("ok") }
                    }
                    // The rule allows two, so two of the four are refused.
                    repeat(4) { client.get("/thing") }
                }
                val refused = reader.collectAllMetrics().single { it.name == "nordicbank.ratelimit.refused" }
                val point = refused.longSumData.points.single()
                point.value shouldBe 2
                point.attributes.get(AttributeKey.stringKey("rule")) shouldBe "test"
            } finally {
                sdk.close()
                GlobalOpenTelemetry.resetForTest()
            }
        }

        test("in Redis each service counts under its own name only")
            .config(enabledIf = { dockerAvailable }) {
                RedisWithUsers().start().use { redis ->
                    val connection = redis.connection("account-service")
                    RedisRateLimiter(connection, prefix = "ratelimit:account-service").use { limiter ->
                        limiter.hit(rule, "kari").allowed shouldBe true
                        limiter.hit(rule, "kari").allowed shouldBe true
                        limiter.hit(rule, "kari").allowed shouldBe false
                    }

                    val client = connection.client()
                    client.connect().use {
                        val commands = it.sync()
                        shouldThrow<RedisCommandExecutionException> { commands.incr("ratelimit:ledger-service:x") }
                        shouldThrow<RedisCommandExecutionException> { commands.set("ratelimit:account-service:x", "0") }
                    }
                    client.shutdown()
                }
            }

        test("if Redis can't be reached the request goes through") {
            val nowhere = RedisConnection("redis://localhost:1")
            RedisRateLimiter(nowhere).use { limiter ->
                repeat(3) { limiter.hit(rule, "kari").allowed shouldBe true }
            }
        }
    })

private class MovingClock(var now: Instant) : Clock() {
    override fun getZone() = ZoneOffset.UTC

    override fun withZone(zone: java.time.ZoneId?) = this

    override fun instant() = now
}
