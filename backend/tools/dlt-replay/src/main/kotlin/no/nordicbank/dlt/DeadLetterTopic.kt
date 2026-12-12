package no.nordicbank.dlt

import no.nordicbank.kafka.KafkaConnection
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Reads the dead letter topic without a consumer group, so reading it never moves anyone's offsets, and
 * sends single events back to where they came from.
 */
class DeadLetterTopic(private val connection: KafkaConnection, val topic: String) {
    fun list(): List<DeadLetter> = consumer().use { consumer ->
        val partitions = consumer.partitionsFor(topic).map { TopicPartition(topic, it.partition()) }
        consumer.assign(partitions)
        consumer.seekToBeginning(partitions)
        val ends = consumer.endOffsets(partitions)
        val letters = mutableListOf<DeadLetter>()
        var polls = 0
        while (partitions.any { consumer.position(it) < ends.getValue(it) } && polls++ < MAX_POLLS) {
            consumer.poll(POLL).forEach { letters += DeadLetter(it) }
        }
        letters.sortedWith(compareBy({ it.record.partition() }, { it.record.offset() }))
    }

    fun find(partition: Int, offset: Long): DeadLetter? = consumer().use { consumer ->
        val topicPartition = TopicPartition(topic, partition)
        consumer.assign(listOf(topicPartition))
        consumer.seek(topicPartition, offset)
        var polls = 0
        var found: DeadLetter? = null
        while (found == null && polls++ < MAX_POLLS) {
            found = consumer.poll(POLL).firstOrNull { it.offset() == offset }?.let { DeadLetter(it) }
        }
        found
    }

    /** Sends the event back and waits until Kafka has it. The ledger books an event once, so twice is harmless. */
    fun replay(letter: DeadLetter) {
        val record = letter.replayTo(topic)
        producer().use { it.send(record).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
    }

    private fun consumer() = KafkaConsumer(
        connection.config() + mapOf<String, Any>(
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
        ),
        StringDeserializer(),
        StringDeserializer(),
    )

    private fun producer() = KafkaProducer(
        connection.config() + mapOf<String, Any>(
            ProducerConfig.ACKS_CONFIG to "all",
            ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG to true,
        ),
        StringSerializer(),
        StringSerializer(),
    )

    private companion object {
        val POLL: Duration = Duration.ofMillis(500)
        const val MAX_POLLS = 40
        const val SEND_TIMEOUT_SECONDS = 30L
    }
}
