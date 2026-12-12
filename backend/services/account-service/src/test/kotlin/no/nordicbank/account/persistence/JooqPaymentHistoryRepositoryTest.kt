package no.nordicbank.account.persistence

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import no.nordicbank.account.payment.PaymentCommand
import java.util.UUID

class JooqPaymentHistoryRepositoryTest :
    FunSpec({
        val kari = UUID.randomUUID()
        val ola = UUID.randomUUID()

        suspend fun pay(owner: UUID, from: String, to: String, amount: Long, message: String) =
            JooqPaymentRepository(TestDatabase.dataSource)
                .pay(PaymentCommand(owner, UUID.randomUUID().toString(), from, to, amount, "NOK", message))

        test("history has both directions, newest first, in pages").config(enabledIf = { dockerAvailable }) {
            val history = JooqPaymentHistoryRepository(TestDatabase.dataSource)
            val karis = TestDatabase.newAccount(kari, 1000_00)
            val olas = TestDatabase.newAccount(ola, 1000_00)
            pay(kari, karis, olas, 10_00, "En")
            pay(ola, olas, karis, 20_00, "To")
            pay(kari, karis, olas, 30_00, "Tre")

            val first = history.history(kari, karis, null, 2).shouldNotBeNull()
            first.entries.map { it.message } shouldBe listOf("Tre", "To")
            first.entries.map { it.incoming } shouldBe listOf(false, true)
            first.entries.all { it.counterpartIban == olas } shouldBe true

            val second = history.history(kari, karis, first.next.shouldNotBeNull(), 2).shouldNotBeNull()
            second.entries.map { it.message } shouldBe listOf("En")
            second.next.shouldBeNull()

            history.history(ola, olas, null, 10).shouldNotBeNull().entries shouldHaveSize 3
        }

        test("someone else's account gives no history").config(enabledIf = { dockerAvailable }) {
            val history = JooqPaymentHistoryRepository(TestDatabase.dataSource)
            val karis = TestDatabase.newAccount(kari, 100_00)
            history.history(ola, karis, null, 10).shouldBeNull()
            history.history(kari, "NO9900000000000", null, 10).shouldBeNull()
        }
    })
