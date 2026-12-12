package no.nordicbank.account.persistence

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.Outcomes
import no.nordicbank.account.audit.Requester
import no.nordicbank.account.support.AccessRequestDto
import no.nordicbank.account.support.AccessStatus
import no.nordicbank.account.support.ChangeAccess
import no.nordicbank.account.support.RequestAccess
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/** A clock the test moves forward by hand. */
private class MovableClock(var now: Instant = Instant.now()) : Clock() {
    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this
}

class JooqSupportAccessRepositoryTest :
    FunSpec({
        fun request(iban: String) = AccessRequestDto(iban, "Kunden ringte om en betaling", "SAK-1001")

        test("a request, a yes, and the yes running out, each with its audit entry")
            .config(enabledIf = { dockerAvailable }) {
                val clock = MovableClock()
                val repository = JooqSupportAccessRepository(TestDatabase.dataSource, clock = clock)
                val audit = JooqAuditLog(TestDatabase.dataSource)
                val kari = Requester(UUID.randomUUID(), "customer-portal", null)
                val per = Requester(UUID.randomUUID(), "support-portal", null)
                val iban = TestDatabase.newAccount(kari.id, 1000)

                val access = repository.request(per, "Per Hansen", request(iban))
                    .shouldBeInstanceOf<RequestAccess.Requested>().access
                repository.request(per, "Per Hansen", request(iban)).shouldBeInstanceOf<RequestAccess.AlreadyOpen>()
                repository.granted(per.id, access.id) shouldBe null

                repository.answer(per, access.id, grant = true) shouldBe ChangeAccess.NotFound
                repository.answer(kari, access.id, grant = true).shouldBeInstanceOf<ChangeAccess.Changed>()
                repository.granted(per.id, access.id)?.customerId shouldBe kari.id
                repository.granted(UUID.randomUUID(), access.id) shouldBe null

                clock.now = clock.now.plus(Duration.ofMinutes(31))
                repository.granted(per.id, access.id) shouldBe null
                repository.forCustomer(kari.id, 10).single().statusAt(clock.now) shouldBe AccessStatus.EXPIRED
                repository.end(kari, access.id) shouldBe ChangeAccess.NotOpen

                // Kari sees both: the request support made about her and her own yes.
                audit.activityOf(kari.id, 10).map { it.event.action } shouldBe
                    listOf(AuditActions.SUPPORT_ACCESS_GRANTED, AuditActions.SUPPORT_ACCESS_REQUESTED)
            }

        test("an unanswered request runs out, and a new one can be made after")
            .config(enabledIf = { dockerAvailable }) {
                val clock = MovableClock()
                val repository = JooqSupportAccessRepository(TestDatabase.dataSource, clock = clock)
                val kari = Requester(UUID.randomUUID(), "customer-portal", null)
                val per = Requester(UUID.randomUUID(), "support-portal", null)
                val iban = TestDatabase.newAccount(kari.id, 1000)

                val first = repository.request(per, "Per Hansen", request(iban))
                    .shouldBeInstanceOf<RequestAccess.Requested>().access
                clock.now = clock.now.plus(Duration.ofMinutes(11))
                repository.answer(kari, first.id, grant = true) shouldBe ChangeAccess.NotOpen
                repository.request(per, "Per Hansen", request(iban)).shouldBeInstanceOf<RequestAccess.Requested>()
            }

        test("support can't ask about an account that isn't there, or their own, and both are logged")
            .config(enabledIf = { dockerAvailable }) {
                val repository = JooqSupportAccessRepository(TestDatabase.dataSource)
                val audit = JooqAuditLog(TestDatabase.dataSource)
                val per = Requester(UUID.randomUUID(), "support-portal", null)
                val own = TestDatabase.newAccount(per.id, 1000)

                repository.request(per, "Per Hansen", request("NO9900000000000")) shouldBe RequestAccess.NoSuchAccount
                repository.request(per, "Per Hansen", request(own)) shouldBe RequestAccess.OwnAccount
                audit.activityOf(per.id, 10).map { it.event.outcome to it.event.details["reason"] } shouldBe
                    listOf(Outcomes.REFUSED to "own_account", Outcomes.REFUSED to "no_account")
            }
    })
