package no.nordicbank.account.persistence

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.Outcomes
import no.nordicbank.account.audit.Requester
import no.nordicbank.account.payment.PaymentCommand
import java.sql.SQLException
import java.util.UUID

class JooqAuditLogTest :
    FunSpec({
        val audit by lazy { JooqAuditLog(TestDatabase.dataSource) }

        fun execute(sql: String) = TestDatabase.dataSource.connection.use { it.createStatement().execute(sql) }

        test("entries are kept per person, newest first, and the chain holds").config(enabledIf = { dockerAvailable }) {
            val kari = Requester(UUID.randomUUID(), "customer-portal", "req-1")
            val ola = Requester(UUID.randomUUID(), "customer-portal", null)
            audit.record(AuditEvent(kari, AuditActions.PAYMENT, Outcomes.DONE, mapOf("amount" to "1.00")))
            audit.record(AuditEvent(ola, AuditActions.PAYMENT, Outcomes.DONE))
            audit.record(AuditEvent(kari, AuditActions.PAYMENT_LIMIT, Outcomes.NEEDS_LOGIN, mapOf("limit" to "9.00")))

            val karis = audit.activityOf(kari.id, 10)
            karis.map { it.event.action } shouldBe listOf(AuditActions.PAYMENT_LIMIT, AuditActions.PAYMENT)
            karis.last().event shouldBe AuditEvent(kari, AuditActions.PAYMENT, Outcomes.DONE, mapOf("amount" to "1.00"))
            audit.check().brokenAt.shouldBeNull()
        }

        test("entries can't be changed or deleted").config(enabledIf = { dockerAvailable }) {
            audit.record(AuditEvent(Requester(UUID.randomUUID(), "customer-portal", null), "x", "y"))
            listOf(
                "update audit_event set outcome = 'done'",
                "delete from audit_event",
                "truncate audit_event",
            ).forEach { sql ->
                shouldThrow<SQLException> { execute(sql) }.message shouldContain "append-only"
            }
        }

        test("a payment and its entry are written together, and the entry goes to Kafka too")
            .config(enabledIf = { dockerAvailable }) {
                val owner = UUID.randomUUID()
                val from = TestDatabase.newAccount(owner, 100_00)
                val to = TestDatabase.newAccount(UUID.randomUUID(), 0)
                val payments = JooqPaymentRepository(TestDatabase.dataSource)
                val command = PaymentCommand(owner, UUID.randomUUID().toString(), from, to, 40_00, "NOK", null)
                    .copy(clientId = "customer-portal", requestId = "req-2")

                payments.pay(command)
                payments.pay(command.copy(idempotencyKey = UUID.randomUUID().toString(), amountMinor = 500_00))
                payments.pay(command) // a replay, no new entry

                val entries = audit.activityOf(owner, 10).reversed()
                entries.map { it.event.outcome } shouldBe listOf(Outcomes.DONE, Outcomes.REFUSED)
                entries[0].event.details["amount"] shouldBe "40.00"
                entries[0].event.requester shouldBe Requester(owner, "customer-portal", "req-2")
                entries[1].event.details["reason"] shouldBe "insufficient_funds"
                val copies = TestDatabase.count(
                    "select count(*) from outbox where topic = ? and payload->>'actorId' = ?",
                    AUDIT_TOPIC,
                    owner.toString(),
                )
                copies shouldBe 2
                audit.check().brokenAt.shouldBeNull()
            }

        test("a limit change is audited with the limit before and after").config(enabledIf = { dockerAvailable }) {
            val kari = Requester(UUID.randomUUID(), "customer-portal", null)
            val limits = JooqPaymentLimitRepository(TestDatabase.dataSource)
            limits.save(kari, 2000_00)
            limits.save(kari, 500_00)

            audit.activityOf(kari.id, 10).map { it.event.details } shouldBe listOf(
                mapOf("limit" to "500.00", "before" to "2000.00"),
                mapOf("limit" to "2000.00"),
            )
        }
    })
