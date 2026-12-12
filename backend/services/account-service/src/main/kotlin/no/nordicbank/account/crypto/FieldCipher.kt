package no.nordicbank.account.crypto

import no.nordicbank.service.OpenBao
import java.util.UUID

/**
 * Encrypts personal data before it goes into Postgres: account names, and payees' names and account numbers.
 * Each value goes with the customer it belongs to, and the key is derived per customer.
 */
interface FieldCipher {
    fun seal(items: List<Pair<UUID, String>>): List<String>

    /** Values that were stored before encryption came in are given back as they are. */
    fun open(items: List<Pair<UUID, String>>): List<String>

    fun seal(owner: UUID, value: String): String = seal(listOf(owner to value)).single()

    companion object {
        /** OpenBao's transit ciphertexts start with this. */
        const val PREFIX = "vault:"

        fun isSealed(value: String) = value.startsWith(PREFIX)
    }
}

/** No encryption. For running the service by hand without OpenBao, and for tests. */
object PlainFields : FieldCipher {
    override fun seal(items: List<Pair<UUID, String>>) = items.map { it.second }

    override fun open(items: List<Pair<UUID, String>>) = items.map { it.second }
}

/**
 * OpenBao's transit engine with a key only account-service may use. The key never leaves OpenBao, so a copy of
 * the database, or someone who can read it, only sees ciphertext. The same value for the same customer gives the
 * same ciphertext, so one payee per account number still holds in the database.
 */
class TransitFields(private val openBao: OpenBao, private val key: String = KEY) : FieldCipher {
    override fun seal(items: List<Pair<UUID, String>>): List<String> =
        openBao.encrypt(key, items.map { (owner, value) -> owner.toString() to value })

    override fun open(items: List<Pair<UUID, String>>): List<String> {
        val sealed = items.withIndex().filter { FieldCipher.isSealed(it.value.second) }
        val opened = openBao.decrypt(key, sealed.map { (_, item) -> item.first.toString() to item.second })
        val byIndex = sealed.map { it.index }.zip(opened).toMap()
        return items.mapIndexed { index, item -> byIndex[index] ?: item.second }
    }

    companion object {
        const val KEY = "account-pii"
    }
}
