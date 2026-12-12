package no.nordicbank.security.redis

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisConnectionException
import no.nordicbank.security.dpop.RedisReplayCache
import no.nordicbank.security.testing.RedisWithUsers
import no.nordicbank.security.testing.dockerAvailable
import java.time.Duration

class RedisConnectionTest :
    FunSpec({
        test("a service logs in with its certificate and only gets to its own keys")
            .config(enabledIf = { dockerAvailable }) {
                RedisWithUsers().start().use { redis ->
                    RedisReplayCache(redis.connection("account-service")).use { cache ->
                        cache.isHealthy() shouldBe true
                        cache.firstUse("proof-1", Duration.ofMinutes(1)) shouldBe true
                        cache.firstUse("proof-1", Duration.ofMinutes(1)) shouldBe false
                    }

                    val client = redis.connection("account-service").client()
                    client.connect().use { connection ->
                        shouldThrow<RedisCommandExecutionException> {
                            connection.sync().set("portal:session:x", "stolen")
                        }.message shouldBe "NOPERM No permissions to access a key"
                        shouldThrow<RedisCommandExecutionException> { connection.sync().get("dpop:jti:proof-1") }
                        shouldThrow<RedisCommandExecutionException> {
                            connection.sync().auth("customer-portal", "")
                        }
                    }
                    client.shutdown()
                }
            }

        test("Redis refuses a client without a certificate, or with one Redis has no user for")
            .config(enabledIf = { dockerAvailable }) {
                RedisWithUsers().start().use { redis ->
                    val client = redis.withoutCertificate().client()
                    shouldThrow<RedisConnectionException> { client.connect() }
                    client.shutdown()

                    RedisReplayCache(redis.connection("e2e")).use { it.isHealthy() shouldBe false }
                }
            }
    })
