package no.nordicbank.account.persistence

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import no.nordicbank.account.audit.Requester
import java.util.UUID

class JooqPaymentLimitRepositoryTest :
    FunSpec({
        test("a limit is saved per customer and can be changed").config(enabledIf = { dockerAvailable }) {
            val repository = JooqPaymentLimitRepository(TestDatabase.dataSource)
            val kari = UUID.randomUUID()
            val ola = UUID.randomUUID()

            repository.find(kari).shouldBeNull()
            val byKari = Requester(kari, "customer-portal", null)
            repository.save(byKari, 2000_00)
            repository.save(byKari, 500_00)
            repository.find(kari) shouldBe 500_00
            repository.find(ola).shouldBeNull()
        }
    })
