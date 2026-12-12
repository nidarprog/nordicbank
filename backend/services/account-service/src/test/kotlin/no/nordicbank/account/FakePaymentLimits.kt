package no.nordicbank.account

import no.nordicbank.account.audit.Requester
import no.nordicbank.account.limit.PaymentLimitRepository
import java.util.UUID

class FakePaymentLimits : PaymentLimitRepository {
    val saved = mutableMapOf<UUID, Long>()

    override suspend fun find(ownerId: UUID): Long? = saved[ownerId]

    override suspend fun save(requester: Requester, limitMinor: Long) {
        saved[requester.id] = limitMinor
    }
}
