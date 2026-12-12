package no.nordicbank.account

import no.nordicbank.account.audit.Requester
import no.nordicbank.account.support.AccessRequestDto
import no.nordicbank.account.support.AccessStatus
import no.nordicbank.account.support.ChangeAccess
import no.nordicbank.account.support.RequestAccess
import no.nordicbank.account.support.SupportAccess
import no.nordicbank.account.support.SupportAccessRepository
import no.nordicbank.account.support.SupportSettings
import java.time.Instant
import java.util.UUID

/** The same rules as the real one, in memory. [owners] says whose account number is whose. */
@Suppress("ReturnCount")
class FakeSupportAccess(
    private val owners: Map<String, UUID>,
    private val settings: SupportSettings = SupportSettings(),
) : SupportAccessRepository {
    val all = mutableListOf<SupportAccess>()
    var now: Instant = Instant.now()

    override suspend fun request(requester: Requester, staffName: String, request: AccessRequestDto): RequestAccess {
        val customer = owners[request.iban] ?: return RequestAccess.NoSuchAccount
        if (customer == requester.id) return RequestAccess.OwnAccount
        all.firstOrNull { it.staffId == requester.id && it.customerId == customer && it.isOpenAt(now) }
            ?.let { return RequestAccess.AlreadyOpen(it) }
        val access = SupportAccess(
            UUID.randomUUID(), customer, requester.id, staffName, request.reason, request.caseRef,
            AccessStatus.REQUESTED, now, now.plus(settings.answerWithin), null, null, null,
        )
        all += access
        return RequestAccess.Requested(access)
    }

    override suspend fun forCustomer(customerId: UUID, limit: Int) =
        all.filter { it.customerId == customerId }.reversed().take(limit)

    override suspend fun forStaff(staffId: UUID, limit: Int) = all.filter {
        it.staffId == staffId
    }.reversed().take(limit)

    override suspend fun answer(requester: Requester, id: UUID, grant: Boolean): ChangeAccess {
        val index = all.indexOfFirst { it.id == id && it.customerId == requester.id }
        if (index < 0) return ChangeAccess.NotFound
        val access = all[index]
        if (access.statusAt(now) != AccessStatus.REQUESTED) return ChangeAccess.NotOpen
        all[index] = if (grant) {
            access.copy(stored = AccessStatus.GRANTED, decidedAt = now, expiresAt = now.plus(settings.accessFor))
        } else {
            access.copy(stored = AccessStatus.DENIED, decidedAt = now)
        }
        return ChangeAccess.Changed(all[index])
    }

    override suspend fun end(requester: Requester, id: UUID): ChangeAccess {
        val index = all.indexOfFirst { it.id == id && requester.id in setOf(it.customerId, it.staffId) }
        if (index < 0) return ChangeAccess.NotFound
        if (!all[index].isOpenAt(now)) return ChangeAccess.NotOpen
        all[index] = all[index].copy(stored = AccessStatus.ENDED, endedAt = now)
        return ChangeAccess.Changed(all[index])
    }

    override suspend fun granted(staffId: UUID, id: UUID) =
        all.firstOrNull { it.id == id && it.staffId == staffId && it.statusAt(now) == AccessStatus.GRANTED }
}
