package no.nordicbank.e2e

import no.nordicbank.kafka.KafkaConnection
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.errors.SslAuthenticationException
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.apache.kafka.common.serialization.StringSerializer
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

private const val PAYMENT_EVENTS = "payments.payment-events.v1"
private const val DEAD_LETTERS = "payments.payment-events.v1.dlt"
private const val GIVE_UP_MS = 5_000

// Kafka only takes TLS, a client logs in with a certificate from our CA, and each user only gets to the topics
// its ACLs name. Before this, anyone who could reach Kafka could put a payment event on the topic and the ledger
// would book it.
fun kafkaChecks() {
    val servers = kafkaConnection.bootstrapServers
    check("Kafka refuses a client without a certificate") {
        val noCertificate = KafkaConnection(servers, caFile = kafkaConnection.caFile)
        writeError(noCertificate, PAYMENT_EVENTS) is SslAuthenticationException
    }
    check("Kafka refuses a client without TLS") {
        writeError(KafkaConnection(servers), PAYMENT_EVENTS) != null
    }
    check("a Kafka user can't write to a topic its ACLs don't name") {
        writeError(kafkaConnection, DEAD_LETTERS) is TopicAuthorizationException
    }
}

// Null when Kafka took the event.
private fun writeError(connection: KafkaConnection, topic: String): Throwable? {
    val producer = KafkaProducer(
        connection.config() + mapOf<String, Any>(
            ProducerConfig.MAX_BLOCK_MS_CONFIG to GIVE_UP_MS,
            ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG to GIVE_UP_MS,
            ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG to GIVE_UP_MS * 2,
        ),
        StringSerializer(),
        StringSerializer(),
    )
    val sent = runCatching {
        producer.send(ProducerRecord(topic, "e2e-acl-check", "{}")).get(GIVE_UP_MS * 3L, TimeUnit.MILLISECONDS)
    }
    producer.close(Duration.ofSeconds(1))
    val error = sent.exceptionOrNull()
    return if (error is ExecutionException) error.cause else error
}
