package no.nordicbank.service

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.IOException
import java.net.http.HttpTimeoutException
import java.time.Duration

class RetryingIoTest :
    FunSpec({
        test("a call that times out a few times gets through, and the waits double") {
            val waits = mutableListOf<Duration>()
            var calls = 0
            val answer = retryingIo(6, Duration.ofSeconds(2), sleep = { waits += it }) {
                calls++
                if (calls < 4) throw HttpTimeoutException("request timed out")
                "credentials"
            }
            answer shouldBe "credentials"
            calls shouldBe 4
            waits shouldBe listOf(Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(8))
        }

        test("gives up after the last try and throws what that one threw") {
            var calls = 0
            val error = shouldThrow<IOException> {
                retryingIo(3, Duration.ofSeconds(1), sleep = {}) {
                    calls++
                    throw IOException("try $calls")
                }
            }
            calls shouldBe 3
            error.message shouldBe "try 3"
        }

        test("an answer that is not an IO error is not tried again") {
            var calls = 0
            shouldThrow<IllegalStateException> {
                retryingIo(6, Duration.ofSeconds(1), sleep = {}) {
                    calls++
                    error("OpenBao answered 403 to /v1/auth/cert/login")
                }
            }
            calls shouldBe 1
        }
    })
