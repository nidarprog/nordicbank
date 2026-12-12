package no.nordicbank.ledger.events

import no.nordicbank.kafka.KafkaConnection
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringSerializer
import java.time.Instant
import java.util.concurrent.TimeUnit

const val PAYMENT_EVENTS_DLT = "$PAYMENT_EVENTS_TOPIC.dlt"

const val DLT_ORIGINAL_TOPIC = "dlt-original-topic"
const val DLT_ORIGINAL_PARTITION = "dlt-original-partition"
const val DLT_ORIGINAL_OFFSET = "dlt-original-offset"
const val DLT_REASON = "dlt-reason"
const val DLT_FAILED_AT = "dlt-failed-at"

/** Where events the ledger can't book are put aside, so they don't block the ones behind them. */
fun interface DeadLetters {
    fun send(record: ConsumerRecord<String, String>, reason: String)
}

/**
 * Sends the event as it came, with its own headers, plus headers saying where it came from and why it
 * failed. Waits until Kafka has it: the consumer commits the offset only after this returns.
 */
class KafkaDeadLetters(connection: KafkaConnection) :
    DeadLetters,
    AutoCloseable {
    private val producer = KafkaProducer(
        connection.config() + mapOf<String, Any>(
            ProducerConfig.CLIENT_ID_CONFIG to "ledger-service-dlt",
            ProducerConfig.ACKS_CONFIG to "all",
            ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG to true,
        ),
        StringSerializer(),
        StringSerializer(),
    )

    override fun send(record: ConsumerRecord<String, String>, reason: String) {
        val letter = ProducerRecord(PAYMENT_EVENTS_DLT, null, record.key(), record.value(), record.headers())
        letter.headers()
            .add(DLT_ORIGINAL_TOPIC, record.topic().toByteArray())
            .add(DLT_ORIGINAL_PARTITION, record.partition().toString().toByteArray())
            .add(DLT_ORIGINAL_OFFSET, record.offset().toString().toByteArray())
            .add(DLT_REASON, reason.take(MAX_REASON).toByteArray())
            .add(DLT_FAILED_AT, Instant.now().toString().toByteArray())
        producer.send(letter).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    override fun close() = producer.close()

    private companion object {
        const val MAX_REASON = 500
        const val SEND_TIMEOUT_SECONDS = 30L
    }
}
