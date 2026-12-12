package no.nordicbank.ledger.events

import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.service.Metrics
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.WakeupException
import org.apache.kafka.common.serialization.StringDeserializer
import org.slf4j.LoggerFactory
import java.time.Duration

private val log = LoggerFactory.getLogger(LedgerConsumer::class.java)

private const val DEAD_LETTERS = "nordicbank.ledger.dead_letters"
private const val DEAD_LETTERS_DESCRIPTION = "Payment events put on the dead letter topic"

/**
 * How long to wait before trying again, and how many times the database may refuse an event for good
 * before it goes to the dead letter topic.
 */
data class RetryPolicy(val delay: Duration = Duration.ofSeconds(2), val attemptsBeforeDeadLetter: Int = 3)

/**
 * Reads payment events and books them. Offsets are committed only after the database commit, so an event
 * is never lost; if the service dies in between, the event comes again and event_id makes it a no-op.
 * An event that can't be booked goes to the dead letter topic, and only then is its offset committed.
 */
class LedgerConsumer(
    connection: KafkaConnection,
    groupId: String,
    private val handler: PaymentEventHandler,
    private val deadLetters: DeadLetters,
    private val retry: RetryPolicy = RetryPolicy(),
) {
    private val consumer = KafkaConsumer(
        connection.config() + mapOf<String, Any>(
            ConsumerConfig.GROUP_ID_CONFIG to groupId,
            ConsumerConfig.CLIENT_ID_CONFIG to groupId,
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
            ConsumerConfig.MAX_POLL_RECORDS_CONFIG to 100,
        ),
        StringDeserializer(),
        StringDeserializer(),
    )

    @Volatile
    private var running = true

    // Blocks until stop() is called. Run it on its own thread.
    fun run() {
        // At 0 from the start, so the alert sees the first dead letter too.
        Metrics.start(DEAD_LETTERS, DEAD_LETTERS_DESCRIPTION)
        consumer.subscribe(listOf(PAYMENT_EVENTS_TOPIC))
        try {
            while (running) pollOnce()
        } catch (e: WakeupException) {
            if (running) throw e
        } finally {
            consumer.close()
        }
    }

    private fun pollOnce() {
        val records = consumer.poll(Duration.ofMillis(POLL_MS))
        if (records.isEmpty) return
        try {
            for (record in records) {
                val outcome = book(record)
                if (outcome is Outcome.Rejected) {
                    deadLetters.send(record, outcome.reason)
                    Metrics.count(DEAD_LETTERS, DEAD_LETTERS_DESCRIPTION)
                    // Committed right away, so a retry of the batch doesn't send it to the dead letter topic again.
                    val next = OffsetAndMetadata(record.offset() + 1)
                    consumer.commitSync(mapOf(TopicPartition(record.topic(), record.partition()) to next))
                }
                log.info("{} at {}-{}: {}", record.key(), record.partition(), record.offset(), outcome)
            }
            consumer.commitSync()
        } catch (e: WakeupException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") e: RuntimeException,
        ) {
            // The database is away, or Kafka didn't take the dead letter. Go back to the last committed
            // offsets and try the batch again. What was booked already comes back as a duplicate.
            log.warn("Booking failed, retrying in {}: {}", retry.delay, e.message)
            rewind()
            Thread.sleep(retry.delay.toMillis())
        }
    }

    // Tries again a few times when the database refuses the event for good, in case it was something else
    // after all. Any other error is thrown, and the whole batch is tried again until it works.
    private fun book(record: ConsumerRecord<String, String>): Outcome {
        val type = record.headers().lastHeader("event-type")?.value()?.let { String(it) }
        var attempt = 1
        while (true) {
            try {
                return handler.handle(type, record.value())
            } catch (
                @Suppress("TooGenericExceptionCaught") e: RuntimeException,
            ) {
                val state = refusedForGood(e) ?: throw e
                if (attempt >= retry.attemptsBeforeDeadLetter) return Outcome.Rejected("database refused it, $state")
                log.warn("Database refused {} ({}), attempt {}", record.key(), state, attempt)
                attempt++
                Thread.sleep(retry.delay.toMillis())
            }
        }
    }

    private fun rewind() {
        val partitions = consumer.assignment()
        val committed = consumer.committed(partitions)
        partitions.forEach { partition ->
            val offset = committed[partition]
            if (offset != null) {
                consumer.seek(partition, offset.offset())
            } else {
                consumer.seekToBeginning(listOf(partition))
            }
        }
    }

    fun stop() {
        running = false
        consumer.wakeup()
    }

    private companion object {
        const val POLL_MS = 500L
    }
}
