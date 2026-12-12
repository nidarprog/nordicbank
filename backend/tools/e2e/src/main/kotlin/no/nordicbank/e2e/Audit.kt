@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import com.nimbusds.jose.util.JSONObjectUtils
import com.nimbusds.jwt.SignedJWT
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.StringDeserializer
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

private const val AUDIT_TOPIC = "audit.audit-events.v1"
private val START = "0".repeat(64)

// The audit log in account-service, and the copy of it on Kafka. The copy is checked here on its own, with
// the hash worked out again from the fields, the way someone without access to the database would.
fun auditChecks(kari: Customer) {
    val kariId = SignedJWT.parse(kari.token).jwtClaimsSet.subject

    check("a fintech can't read the customer's activity log") {
        val url = "$accountsPublic/activity"
        get("$accounts/activity", "DPoP ${kari.token}", kari.key.proof("GET", url, kari.token)).statusCode() == 403
    }
    val status = JSONObjectUtils.parse(get("$accounts/health/audit").body())
    val entries = (status["entries"] as Number?)?.toLong() ?: 0
    check("the audit chain in account-service holds") { status["status"] == "OK" && entries > 0 }

    val copy = auditCopy(entries)
    check("every audit entry has reached Kafka") { copy.size >= entries }
    check("the copy on Kafka checks out on its own, hash by hash") { firstBreak(copy) == null }
    check("kari's payment and the refused overdraft are in it, with the fintech as the client") {
        val karis = copy.filter { it["actorId"] == kariId && it["clientId"] == "fintech-simulator" }
        val details = karis.map { it["outcome"] to (it["details"] as Map<*, *>) }
        details.any { (outcome, it) -> outcome == "done" && it["amount"] == "250.00" } &&
            details.any { (outcome, it) -> outcome == "refused" && it["reason"] == "insufficient_funds" }
    }
}

// Reads the whole audit topic, one record per entry. Waits a little for the outbox if Kafka has fewer entries
// than the database.
private fun auditCopy(atLeast: Long): List<Map<String, Any?>> {
    val consumer = KafkaConsumer(
        kafkaConnection.config() + mapOf<String, Any>(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false),
        StringDeserializer(),
        StringDeserializer(),
    )
    return consumer.use {
        val partition = TopicPartition(AUDIT_TOPIC, 0)
        it.assign(listOf(partition))
        it.seekToBeginning(listOf(partition))
        val records = mutableListOf<Map<String, Any?>>()
        val deadline = Instant.now().plusSeconds(20)
        while (records.distinctBy { r -> r["id"] }.size < atLeast && Instant.now().isBefore(deadline)) {
            it.poll(Duration.ofMillis(500)).forEach { record -> records += JSONObjectUtils.parse(record.value()) }
        }
        // The outbox sends at least once, so an entry can be there twice, for example when Kafka asks it to send
        // again just after starting. The id says which, and the first one is kept.
        records.distinctBy { r -> r["id"] }
    }
}

private fun firstBreak(records: List<Map<String, Any?>>): Any? {
    var expectedPrev = START
    for (record in records) {
        if (record["prevHash"] != expectedPrev || record["hash"] != hash(record)) return record["id"]
        expectedPrev = record["hash"] as String
    }
    return null
}

// The same fields, in the same order, as AuditChain in account-service.
private fun hash(record: Map<String, Any?>): String {
    val details = (record["details"] as Map<*, *>).entries
        .map { it.key.toString() to it.value.toString() }
        .sortedBy { it.first }
        .joinToString(",", "{", "}") { (key, value) -> "${quote(key)}:${quote(value)}" }
    val text = listOf(
        (record["id"] as Number).toLong().toString(),
        record["occurredAt"],
        record["actorId"],
        record["clientId"],
        record["requestId"] ?: "",
        record["action"],
        record["outcome"],
        details,
        record["prevHash"],
    ).joinToString("\n")
    return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}

private fun quote(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
