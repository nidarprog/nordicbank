package no.nordicbank.account.crypto

import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory
import java.util.UUID
import javax.sql.DataSource

private val log = LoggerFactory.getLogger("no.nordicbank.account.crypto.EncryptExisting")

/**
 * Encrypts what was stored before encryption came in, at startup. A row is only changed if it still has the text
 * that was read, so two instances starting at once don't encrypt the same value twice.
 */
fun encryptExisting(dataSource: DataSource, cipher: FieldCipher) {
    val done =
        encrypt(dataSource, cipher, "account", listOf("name")) +
            encrypt(dataSource, cipher, "payee", listOf("name", "iban"))
    if (done > 0) log.info("Encrypted {} rows stored before encryption", done)
}

private fun encrypt(dataSource: DataSource, cipher: FieldCipher, table: String, columns: List<String>): Int =
    dataSource.connection.use { connection ->
        val dsl = DSL.using(connection, SQLDialect.POSTGRES)
        val plain = columns.joinToString(" or ") { "$it not like '${FieldCipher.PREFIX}%'" }
        val rows = dsl.resultQuery("select id, owner_id, ${columns.joinToString()} from $table where $plain").fetch()
        rows.sumOf { row ->
            val owner = row.get("owner_id", UUID::class.java)
            val values = columns.map { row.get(it, String::class.java) }
            val sealed = values.map { if (FieldCipher.isSealed(it)) it else cipher.seal(owner, it) }
            val set = columns.joinToString { "$it = ?" }
            val same = columns.joinToString(" and ") { "$it = ?" }
            dsl.execute(
                "update $table set $set where id = ? and $same",
                *(sealed + row.get("id") + values).toTypedArray(),
            )
        }
    }
