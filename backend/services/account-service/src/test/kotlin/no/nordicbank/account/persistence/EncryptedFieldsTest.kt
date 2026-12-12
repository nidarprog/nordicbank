package no.nordicbank.account.persistence

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import no.nordicbank.account.audit.Requester
import no.nordicbank.account.crypto.FieldCipher
import no.nordicbank.account.crypto.encryptExisting
import no.nordicbank.account.payee.AddPayee
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import java.util.Base64
import java.util.UUID

// Stands in for OpenBao: the same value for the same owner always gives the same text, and it only opens again
// for that owner.
private object TestCipher : FieldCipher {
    override fun seal(items: List<Pair<UUID, String>>) = items.map { (owner, value) ->
        FieldCipher.PREFIX + "t:" +
            Base64.getEncoder().encodeToString("$owner|$value".toByteArray())
    }

    override fun open(items: List<Pair<UUID, String>>) = items.map { (owner, value) ->
        if (!FieldCipher.isSealed(value)) return@map value
        val (who, plain) = String(
            Base64.getDecoder().decode(value.removePrefix(FieldCipher.PREFIX + "t:")),
        ).split("|", limit = 2)
        check(who == owner.toString()) { "wrong owner" }
        plain
    }
}

class EncryptedFieldsTest :
    FunSpec({
        fun stored(sql: String, id: UUID) = DSL.using(TestDatabase.dataSource, SQLDialect.POSTGRES)
            .resultQuery(sql, id).fetchOne()!!.intoArray().map { it.toString() }

        test("payees are stored encrypted, read back as text and still saved only once per account number")
            .config(enabledIf = { dockerAvailable }) {
                val repository = JooqPayeeRepository(TestDatabase.dataSource, cipher = TestCipher)
                val kari = Requester(UUID.randomUUID(), "customer-portal", null)

                val added = repository.add(kari, "Ola", "NO0300000000033").shouldBeInstanceOf<AddPayee.Added>()
                repository.add(kari, "Ola again", "NO0300000000033") shouldBe AddPayee.AlreadySaved
                stored("select name, iban from payee where id = ?", added.payee.id).forEach {
                    it shouldStartWith
                        "vault:"
                }
                repository.list(kari.id).map { it.name to it.iban } shouldBe listOf("Ola" to "NO0300000000033")
            }

        test("rows stored before encryption are encrypted at startup and read the same as before")
            .config(enabledIf = { dockerAvailable }) {
                val owner = UUID.randomUUID()
                val id = UUID.randomUUID()
                DSL.using(TestDatabase.dataSource, SQLDialect.POSTGRES).execute(
                    "insert into account (id, owner_id, iban, name, currency, balance_minor) " +
                        "values (?, ?, ?, ?, 'NOK', 0)",
                    id,
                    owner,
                    "NO93" + id.toString().filter(Char::isDigit).take(11).padEnd(11, '0'),
                    "Brukskonto",
                )
                encryptExisting(TestDatabase.dataSource, TestCipher)
                stored("select name from account where id = ?", id).single() shouldStartWith "vault:"
                JooqAccountRepository(TestDatabase.dataSource, TestCipher).findByOwner(owner).map { it.name } shouldBe
                    listOf("Brukskonto")
            }
    })
