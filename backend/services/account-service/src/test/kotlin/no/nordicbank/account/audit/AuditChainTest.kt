package no.nordicbank.account.audit

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.util.UUID

class AuditChainTest :
    FunSpec({
        val kari = Requester(UUID.randomUUID(), "customer-portal", "req-1")

        fun chain(vararg events: AuditEvent): List<AuditEntry> {
            var prev = AuditChain.START
            return events.mapIndexed { index, event ->
                val id = index + 1L
                val at = Instant.parse("2026-12-07T10:00:00Z").plusSeconds(id)
                AuditEntry(id, at, event, prev, AuditChain.hash(id, at, event, prev)).also { prev = it.hash }
            }
        }

        val entries = chain(
            AuditEvent(kari, AuditActions.PAYMENT, Outcomes.DONE, mapOf("amount" to "250.00", "to" to "NO03")),
            AuditEvent(kari, AuditActions.PAYMENT, Outcomes.REFUSED, mapOf("reason" to "insufficient_funds")),
            AuditEvent(kari, AuditActions.PAYMENT_LIMIT, Outcomes.DONE, mapOf("limit" to "2000.00")),
        )

        test("an untouched chain holds") {
            AuditChain.firstBreak(entries.asSequence()).shouldBeNull()
        }

        test("a changed amount breaks the chain at that entry") {
            val changed = entries.toMutableList()
            val smaller = changed[0].event.copy(details = mapOf("amount" to "2.50", "to" to "NO03"))
            changed[0] = changed[0].copy(event = smaller)
            AuditChain.firstBreak(changed.asSequence()) shouldBe 1
        }

        test("a changed entry with a new hash breaks the one after it") {
            val changed = entries.toMutableList()
            val event = changed[1].event.copy(outcome = Outcomes.DONE)
            val rehashed = AuditChain.hash(2, changed[1].occurredAt, event, changed[1].prevHash)
            changed[1] = changed[1].copy(event = event, hash = rehashed)
            AuditChain.firstBreak(changed.asSequence()) shouldBe 3
        }

        test("a removed entry breaks the chain") {
            AuditChain.firstBreak((entries - entries[1]).asSequence()) shouldBe 3
        }

        test("the order of the details doesn't change the hash") {
            val a = AuditEvent(kari, "x", "y", linkedMapOf("a" to "1", "b" to "2"))
            val b = AuditEvent(kari, "x", "y", linkedMapOf("b" to "2", "a" to "1"))
            val at = Instant.EPOCH
            AuditChain.hash(1, at, a, AuditChain.START) shouldBe AuditChain.hash(1, at, b, AuditChain.START)
        }
    })
