package no.nordicbank.account.persistence

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import no.nordicbank.account.payment.PaymentCommand
import no.nordicbank.account.payment.PaymentResult
import java.util.UUID

/** The money rules, checked against a real PostgreSQL. Skipped when Docker is not available. */
class JooqPaymentRepositoryTest :
    FunSpec({
        val kari = UUID.randomUUID()
        val ola = UUID.randomUUID()

        fun command(from: String, to: String, amount: Long, key: String = UUID.randomUUID().toString()) =
            PaymentCommand(kari, key, from, to, amount, "NOK", "Test")

        fun events(iban: String) =
            TestDatabase.count("select count(*) from outbox where payload ->> 'debitIban' = ?", iban)

        test("payment moves the money and writes one event").config(enabledIf = { dockerAvailable }) {
            val repository = JooqPaymentRepository(TestDatabase.dataSource)
            val from = TestDatabase.newAccount(kari, 100_00)
            val to = TestDatabase.newAccount(ola, 5_00)

            val result = repository.pay(command(from, to, 25_50))

            result.shouldBeInstanceOf<PaymentResult.Created>()
            TestDatabase.balance(from) shouldBe 74_50
            TestDatabase.balance(to) shouldBe 30_50
            events(from) shouldBe 1
            val payload = TestDatabase.dataSource.connection.use { connection ->
                connection.prepareStatement("select payload::text from outbox where payload ->> 'debitIban' = ?").use {
                    it.setString(1, from)
                    it.executeQuery().use { rows -> rows.next().let { rows.getString(1) } }
                }
            }
            payload shouldContain """"amountMinor": 2550"""
            payload shouldContain """"paymentId": "${result.payment.id}""""
            payload shouldContain """"creditOwnerId": "$ola""""
        }

        test("same key and same request is paid once").config(enabledIf = { dockerAvailable }) {
            val repository = JooqPaymentRepository(TestDatabase.dataSource)
            val from = TestDatabase.newAccount(kari, 100_00)
            val to = TestDatabase.newAccount(ola, 0)
            val request = command(from, to, 10_00)

            val first = repository.pay(request)
            val second = repository.pay(request)

            first.shouldBeInstanceOf<PaymentResult.Created>()
            second.shouldBeInstanceOf<PaymentResult.Replayed>()
            second.payment shouldBe first.payment
            TestDatabase.balance(from) shouldBe 90_00
            events(from) shouldBe 1
        }

        test("same key with a different request is refused").config(enabledIf = { dockerAvailable }) {
            val repository = JooqPaymentRepository(TestDatabase.dataSource)
            val from = TestDatabase.newAccount(kari, 100_00)
            val to = TestDatabase.newAccount(ola, 0)
            val request = command(from, to, 10_00)
            repository.pay(request)

            repository.pay(request.copy(amountMinor = 90_00)) shouldBe PaymentResult.IdempotencyKeyReused
            TestDatabase.balance(from) shouldBe 90_00
        }

        test("another customer's account can't be used and looks like it doesn't exist")
            .config(enabledIf = { dockerAvailable }) {
                val repository = JooqPaymentRepository(TestDatabase.dataSource)
                val olasAccount = TestDatabase.newAccount(ola, 100_00)
                val karisAccount = TestDatabase.newAccount(kari, 0)

                repository.pay(command(olasAccount, karisAccount, 1_00)) shouldBe PaymentResult.AccountNotFound
                repository.pay(command("NO9900000000000", karisAccount, 1_00)) shouldBe PaymentResult.AccountNotFound
                TestDatabase.balance(olasAccount) shouldBe 100_00
            }

        test("balance can't go below zero, but can reach exactly zero").config(enabledIf = { dockerAvailable }) {
            val repository = JooqPaymentRepository(TestDatabase.dataSource)
            val from = TestDatabase.newAccount(kari, 50_00)
            val to = TestDatabase.newAccount(ola, 0)

            repository.pay(command(from, to, 50_01)) shouldBe PaymentResult.InsufficientFunds
            TestDatabase.balance(from) shouldBe 50_00
            repository.pay(command(from, to, 50_00)).shouldBeInstanceOf<PaymentResult.Created>()
            TestDatabase.balance(from) shouldBe 0
        }

        test("unknown creditor, same account and other currency are refused").config(enabledIf = { dockerAvailable }) {
            val repository = JooqPaymentRepository(TestDatabase.dataSource)
            val from = TestDatabase.newAccount(kari, 100_00)
            val euro = TestDatabase.newAccount(ola, 0, currency = "EUR")

            repository.pay(command(from, "NO9900000000000", 1_00)) shouldBe PaymentResult.UnknownCreditor
            repository.pay(command(from, from, 1_00)) shouldBe PaymentResult.SameAccount
            repository.pay(command(from, euro, 1_00)) shouldBe PaymentResult.CurrencyMismatch
            TestDatabase.balance(from) shouldBe 100_00
            events(from) shouldBe 0
        }

        test("parallel payments never spend more than the balance").config(enabledIf = { dockerAvailable }) {
            val repository = JooqPaymentRepository(TestDatabase.dataSource)
            val from = TestDatabase.newAccount(kari, 10_00)
            val to = TestDatabase.newAccount(ola, 0)

            val results = coroutineScope {
                (1..25).map { async(Dispatchers.IO) { repository.pay(command(from, to, 1_00)) } }.awaitAll()
            }

            results.filterIsInstance<PaymentResult.Created>() shouldHaveSize 10
            results.count { it == PaymentResult.InsufficientFunds } shouldBe 15
            TestDatabase.balance(from) shouldBe 0
            TestDatabase.balance(to) shouldBe 10_00
        }

        test("parallel retries with the same key pay once").config(enabledIf = { dockerAvailable }) {
            val repository = JooqPaymentRepository(TestDatabase.dataSource)
            val from = TestDatabase.newAccount(kari, 100_00)
            val to = TestDatabase.newAccount(ola, 0)
            val request = command(from, to, 7_00)

            val results = coroutineScope {
                (1..10).map { async(Dispatchers.IO) { repository.pay(request) } }.awaitAll()
            }

            results.filterIsInstance<PaymentResult.Created>() shouldHaveSize 1
            results.filterIsInstance<PaymentResult.Replayed>() shouldHaveSize 9
            TestDatabase.balance(from) shouldBe 93_00
            events(from) shouldBe 1
        }

        test("opposite payments at the same time don't deadlock").config(enabledIf = { dockerAvailable }) {
            val repository = JooqPaymentRepository(TestDatabase.dataSource)
            val karis = TestDatabase.newAccount(kari, 100_00)
            val olas = TestDatabase.newAccount(ola, 100_00)

            val results = coroutineScope {
                (1..20).map { n ->
                    async(Dispatchers.IO) {
                        if (n % 2 == 0) {
                            repository.pay(command(karis, olas, 1_00))
                        } else {
                            val key = UUID.randomUUID().toString()
                            repository.pay(PaymentCommand(ola, key, olas, karis, 1_00, "NOK", null))
                        }
                    }
                }.awaitAll()
            }

            results.filterIsInstance<PaymentResult.Created>() shouldHaveSize 20
            (TestDatabase.balance(karis) + TestDatabase.balance(olas)) shouldBe 200_00
        }
    })
