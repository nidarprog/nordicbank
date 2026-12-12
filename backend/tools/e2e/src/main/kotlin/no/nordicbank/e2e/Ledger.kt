@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import com.nimbusds.jose.util.JSONArrayUtils
import com.nimbusds.jose.util.JSONObjectUtils
import no.nordicbank.dlt.DeadLetterTopic
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.UUID

private const val TOPIC = "payments.payment-events.v1"
private const val DEAD_LETTERS = "payments.payment-events.v1.dlt"

fun ledgerChecks(kari: Customer, ola: Customer, paymentEvent: ConsumerRecord<String, String>?) {
    check("ledger needs a token") { get("$ledger/ledger/accounts").statusCode() == 401 }
    check("ledger has caught up with the payment events") { ledgerCaughtUp() }
    check("ledger balances match account-service for kari and ola") { reconciled(kari, ola) }

    // Kafka delivers at least once, so the same event can arrive twice. Send it again on purpose.
    check("the same event sent again doesn't change the books") {
        requireNotNull(paymentEvent) { "no payment event to resend" }
        KafkaProducer(kafkaConnection.config(), StringSerializer(), StringSerializer())
            .use { producer ->
                val copy = ProducerRecord(TOPIC, paymentEvent.key(), paymentEvent.value())
                paymentEvent.headers().forEach { copy.headers().add(it) }
                producer.send(copy).get()
            }
        ledgerCaughtUp() && reconciled(kari, ola)
    }
    deadLetterChecks(kari, ola)
    reconciliationChecks()
}

// The ledger's job logs in with its own client, reads every balance from account-service and compares.
// A run that starts after the checks above have settled must find nothing.
private fun reconciliationChecks() {
    val start = Instant.now()
    check("the reconciliation job finds account-service and the ledger in agreement") {
        val deadline = start.plusSeconds(90)
        var agrees = false
        while (!agrees && Instant.now().isBefore(deadline)) {
            val status = JSONObjectUtils.parse(get("$ledger/health/reconciliation").body())
            val checkedAt = (status["checkedAt"] as String?)?.let { Instant.parse(it) }
            agrees = status["status"] == "OK" &&
                checkedAt != null &&
                checkedAt.isAfter(start) &&
                (status["accounts"] as Number).toInt() >= 3
            if (!agrees) Thread.sleep(2000)
        }
        agrees
    }
}

// A broken event must not be lost and must not stop the events behind it.
private fun deadLetterChecks(kari: Customer, ola: Customer) {
    val key = "e2e-broken-${UUID.randomUUID()}"
    KafkaProducer(kafkaConnection.config(), StringSerializer(), StringSerializer())
        .use { producer ->
            val broken = ProducerRecord(TOPIC, key, "{not a payment")
            broken.headers().add("event-type", "PaymentCompleted".toByteArray())
            producer.send(broken).get()
        }
    val letter = findDeadLetter(key) { true }
    check("a broken event goes to the dead letter topic and says where it came from") {
        letter != null &&
            letter.value() == "{not a payment" &&
            letter.header("dlt-original-topic") == TOPIC &&
            letter.header("dlt-original-offset") != null &&
            letter.header("dlt-reason").orEmpty().startsWith("invalid event")
    }
    check("the ledger moves on past the broken event and still agrees with account-service") {
        ledgerCaughtUp() && reconciled(kari, ola)
    }
    // Sent back while still broken, it must land on the dead letter topic again, saying where it was sent from.
    check("a dead letter sent back with dlt-replay is tried again by the ledger") {
        requireNotNull(letter) { "no dead letter to send back" }
        val tool = DeadLetterTopic(kafkaConnection, DEAD_LETTERS)
        val position = "${letter.partition()}:${letter.offset()}"
        tool.replay(requireNotNull(tool.find(letter.partition(), letter.offset())))
        val again = findDeadLetter(key) { it.header("replayed-from") == "$DEAD_LETTERS/$position" }
        again != null && ledgerCaughtUp()
    }
}

private fun ConsumerRecord<String, String>.header(name: String) =
    headers().lastHeader(name)?.value()?.let { String(it) }

private fun findDeadLetter(
    key: String,
    matches: (ConsumerRecord<String, String>) -> Boolean,
): ConsumerRecord<String, String>? = KafkaConsumer(
    kafkaConnection.config() + mapOf<String, Any>(
        ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
    ),
    StringDeserializer(),
    StringDeserializer(),
).use { consumer ->
    val partitions = consumer.partitionsFor(DEAD_LETTERS).map { TopicPartition(it.topic(), it.partition()) }
    consumer.assign(partitions)
    consumer.seekToBeginning(partitions)
    val deadline = Instant.now().plusSeconds(20)
    var found: ConsumerRecord<String, String>? = null
    while (found == null && Instant.now().isBefore(deadline)) {
        found = consumer.poll(Duration.ofMillis(500)).firstOrNull { it.key() == key && matches(it) }
    }
    found
}

private fun ledgerBalances(customer: Customer): Map<String, BigDecimal> {
    val proof = customer.key.proof("GET", "$ledgerPublic/ledger/accounts", customer.ledgerToken)
    val response = get("$ledger/ledger/accounts", "DPoP ${customer.ledgerToken}", proof)
    require(response.statusCode() == 200) { "ledger answered ${response.statusCode()}" }
    return JSONArrayUtils.parse(response.body()).map { it as Map<*, *> }.associate {
        it["iban"] as String to BigDecimal((it["balance"] as Map<*, *>)["amount"] as String)
    }
}

private fun reconciled(kari: Customer, ola: Customer): Boolean {
    val karis = ledgerBalances(kari)
    val olas = ledgerBalances(ola)
    val matches = karis[KARI_CHECKING] == balance(kari, KARI_CHECKING) &&
        karis["NO0300000000022"] == balance(kari, "NO0300000000022") &&
        olas[OLA_CHECKING] == balance(ola, OLA_CHECKING)
    if (!matches) println("  ledger $karis $olas")
    return matches
}

// True when the ledger's consumer group has committed up to the end of every partition.
private fun ledgerCaughtUp(): Boolean = AdminClient.create(kafkaConnection.config())
    .use { admin ->
        val partitions = admin.describeTopics(listOf(TOPIC)).allTopicNames().get().getValue(TOPIC).partitions()
            .map { TopicPartition(TOPIC, it.partition()) }
        val deadline = Instant.now().plusSeconds(20)
        var caughtUp = false
        while (!caughtUp && Instant.now().isBefore(deadline)) {
            val ends = admin.listOffsets(partitions.associateWith { OffsetSpec.latest() }).all().get()
            val committed = admin.listConsumerGroupOffsets("ledger-service").partitionsToOffsetAndMetadata().get()
            caughtUp = partitions.all { (committed[it]?.offset() ?: 0L) >= ends.getValue(it).offset() }
            if (!caughtUp) Thread.sleep(250)
        }
        caughtUp
    }
