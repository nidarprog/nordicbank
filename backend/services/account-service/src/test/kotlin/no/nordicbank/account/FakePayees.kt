package no.nordicbank.account

import no.nordicbank.account.audit.Requester
import no.nordicbank.account.payee.AddPayee
import no.nordicbank.account.payee.MAX_PAYEES
import no.nordicbank.account.payee.Payee
import no.nordicbank.account.payee.PayeeRepository
import java.util.UUID

class FakePayees : PayeeRepository {
    val saved = mutableMapOf<UUID, MutableList<Payee>>()

    override suspend fun list(ownerId: UUID): List<Payee> = saved[ownerId].orEmpty().sortedBy { it.name.lowercase() }

    override suspend fun add(requester: Requester, name: String, iban: String): AddPayee {
        val mine = saved.getOrPut(requester.id) { mutableListOf() }
        return when {
            mine.any { it.iban == iban } -> AddPayee.AlreadySaved
            mine.size >= MAX_PAYEES -> AddPayee.Full
            else -> Payee(UUID.randomUUID(), name, iban).also { mine += it }.let { AddPayee.Added(it) }
        }
    }

    override suspend fun remove(requester: Requester, id: UUID): Boolean =
        saved[requester.id]?.removeIf { it.id == id } == true
}
