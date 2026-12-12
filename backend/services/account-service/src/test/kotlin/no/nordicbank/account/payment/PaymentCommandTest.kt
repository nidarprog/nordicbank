package no.nordicbank.account.payment

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.util.UUID

class PaymentCommandTest :
    FunSpec({
        val owner = UUID.randomUUID()
        val valid = PaymentRequestDto("NO0300000000011", "NO0300000000033", "250.00", "NOK", "Middag")

        test("amounts are parsed to minor units without floating point") {
            amountMinor("250.00") shouldBe 25000
            amountMinor("0.1") shouldBe 10
            amountMinor("0.01") shouldBe 1
            amountMinor("19.99") shouldBe 1999
            amountMinor("999999999.99") shouldBe 99999999999
        }

        test("zero, negative, too many decimals and other formats are refused") {
            listOf("0", "0.00", "-5", "1.005", "1e3", "1,50", " 1", "", "abc", "1234567890").forEach {
                amountMinor(it) shouldBe null
            }
        }

        test("valid request becomes a command for the token's owner") {
            val command = valid.toCommand(owner, "key-1234567890abcdef")
            command?.ownerId shouldBe owner
            command?.amountMinor shouldBe 25000
        }

        test("bad iban, currency or message is refused") {
            valid.copy(toIban = "not an iban").toCommand(owner, "k") shouldBe null
            valid.copy(currency = "nok").toCommand(owner, "k") shouldBe null
            valid.copy(message = "x".repeat(141)).toCommand(owner, "k") shouldBe null
            valid.copy(message = "line\nbreak").toCommand(owner, "k") shouldBe null
        }

        test("request hash changes when anything in the request changes") {
            val command = valid.toCommand(owner, "k")!!
            command.requestHash() shouldBe command.copy().requestHash()
            command.requestHash() shouldNotBe command.copy(amountMinor = 25001).requestHash()
            command.requestHash() shouldNotBe command.copy(toIban = "NO0300000000022").requestHash()
            command.requestHash() shouldNotBe command.copy(message = null).requestHash()
        }
    })
