package no.nordicbank.account.persistence

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.Requester
import no.nordicbank.account.payee.AddPayee
import no.nordicbank.account.payee.MAX_PAYEES
import java.util.UUID

class JooqPayeeRepositoryTest :
    FunSpec({
        test("payees are saved per customer, once per account number, with an audit entry for each change")
            .config(enabledIf = { dockerAvailable }) {
                val repository = JooqPayeeRepository(TestDatabase.dataSource)
                val audit = JooqAuditLog(TestDatabase.dataSource)
                val kari = Requester(UUID.randomUUID(), "customer-portal", null)
                val ola = Requester(UUID.randomUUID(), "customer-portal", null)

                val added = repository.add(kari, "ola", "NO0300000000033").shouldBeInstanceOf<AddPayee.Added>()
                repository.add(kari, "Anne", "NO0300000000044").shouldBeInstanceOf<AddPayee.Added>()
                repository.add(kari, "Ola again", "NO0300000000033") shouldBe AddPayee.AlreadySaved
                repository.list(kari.id).map { it.name } shouldBe listOf("Anne", "ola")
                repository.list(ola.id) shouldBe emptyList()

                repository.remove(ola, added.payee.id) shouldBe false
                repository.remove(kari, added.payee.id) shouldBe true
                repository.list(kari.id).map { it.name } shouldBe listOf("Anne")
                audit.activityOf(kari.id, 10).map { it.event.action } shouldBe
                    listOf(AuditActions.PAYEE_REMOVED, AuditActions.PAYEE_ADDED, AuditActions.PAYEE_ADDED)
            }

        test("a customer can't go over the limit").config(enabledIf = { dockerAvailable }) {
            val repository = JooqPayeeRepository(TestDatabase.dataSource)
            val kari = Requester(UUID.randomUUID(), "customer-portal", null)
            repeat(MAX_PAYEES) { repository.add(kari, "P$it", "NO03000000${"%05d".format(it)}") }
            repository.add(kari, "One more", "NO0300000000099") shouldBe AddPayee.Full
        }
    })
