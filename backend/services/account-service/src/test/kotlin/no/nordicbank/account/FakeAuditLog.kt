package no.nordicbank.account

import no.nordicbank.account.audit.AuditChain
import no.nordicbank.account.audit.AuditCheck
import no.nordicbank.account.audit.AuditEntry
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.AuditLog
import no.nordicbank.account.audit.CUSTOMER_DETAIL
import java.time.Instant
import java.util.UUID

class FakeAuditLog : AuditLog {
    val entries = mutableListOf<AuditEntry>()
    val events get() = entries.map { it.event }

    override suspend fun record(event: AuditEvent) {
        val id = entries.size + 1L
        val prev = entries.lastOrNull()?.hash ?: AuditChain.START
        val at = Instant.parse("2026-12-07T10:00:00Z").plusSeconds(id)
        entries += AuditEntry(id, at, event, prev, AuditChain.hash(id, at, event, prev))
    }

    override suspend fun activityOf(personId: UUID, limit: Int) =
        entries.filter { it.event.requester.id == personId || it.event.details[CUSTOMER_DETAIL] == personId.toString() }
            .reversed()
            .take(limit)

    override suspend fun search(person: UUID?, before: Long?, limit: Int) = entries
        .filter {
            person == null ||
                it.event.requester.id == person ||
                it.event.details[CUSTOMER_DETAIL] == person.toString()
        }
        .filter { before == null || it.id < before }
        .reversed()
        .take(limit)

    override suspend fun check() = AuditCheck(entries.size.toLong(), AuditChain.firstBreak(entries.asSequence()))
}
