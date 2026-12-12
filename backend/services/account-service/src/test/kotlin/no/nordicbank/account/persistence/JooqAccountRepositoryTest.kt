package no.nordicbank.account.persistence

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import no.nordicbank.security.testing.TestImages
import no.nordicbank.service.Database
import no.nordicbank.service.DatabaseSettings
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID

/** Runs the real Flyway migrations against a real PostgreSQL. Skipped when Docker is not available. */
class JooqAccountRepositoryTest :
    FunSpec({
        val kari = UUID.fromString("3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c01")

        test("migrations apply and accounts are scoped to their owner").config(enabledIf = { dockerAvailable }) {
            PostgreSQLContainer(TestImages.POSTGRES).use { postgres ->
                postgres.start()
                Database.createDataSource(
                    DatabaseSettings(postgres.jdbcUrl, postgres.username, postgres.password, 2, demoData = true),
                    "test",
                ).use { dataSource ->
                    Database.migrate(dataSource, includeDemoData = true)
                    val repository = JooqAccountRepository(dataSource)

                    repository.isHealthy() shouldBe true
                    val accounts = repository.findByOwner(kari)
                    accounts shouldHaveSize 2
                    accounts.map { it.name } shouldBe listOf("Brukskonto", "Sparekonto")
                    accounts.first().balanceMinor shouldBe 2450075
                    repository.findByOwner(UUID.randomUUID()) shouldHaveSize 0
                    repository.all().map { it.iban } shouldBe
                        listOf("NO0300000000011", "NO0300000000022", "NO0300000000033")
                }
            }
        }
    })
