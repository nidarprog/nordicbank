package no.nordicbank.portal.events

import no.nordicbank.kafka.KafkaConnection
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.WakeupException
import org.apache.kafka.common.serialization.StringDeserializer
import org.slf4j.LoggerFactory
import java.time.Duration

private val log = LoggerFactory.getLogger(PaymentEventReader::class.java)

/**
 * Reads the payment topic from the end, without a consumer group, and passes each event to [incoming]. Every
 * portal instance reads all of it, since the customer can be connected to any of them. Nothing is committed:
 * after a restart it starts at the end again, and what came in meanwhile is in the history.
 */
class PaymentEventReader(connection: KafkaConnection, private val incoming: IncomingPayments) {
    private val consumer = KafkaConsumer(
        connection.config() + mapOf<String, Any>(
            ConsumerConfig.CLIENT_ID_CONFIG to "customer-portal",
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
        ),
        StringDeserializer(),
        StringDeserializer(),
    )

    @Volatile
    private var running = true

    // Blocks until stop() is called. Run it on its own thread.
    fun run() {
        try {
            assignAtEnd()
            while (running) {
                for (record in consumer.poll(Duration.ofMillis(POLL_MS))) {
                    val type = record.headers().lastHeader("event-type")?.value()?.let { String(it) }
                    incoming.publish(type, record.value())
                }
            }
        } catch (e: WakeupException) {
            if (running) throw e
        } finally {
            consumer.close()
        }
    }

    // Kafka may not be up yet when the portal starts. The portal works without it, only without the notices.
    private fun assignAtEnd() {
        while (running) {
            try {
                val partitions = consumer.partitionsFor(PAYMENT_EVENTS_TOPIC).map {
                    TopicPartition(it.topic(), it.partition())
                }
                consumer.assign(partitions)
                consumer.seekToEnd(partitions)
                log.info("Reading {} from the end, {} partitions", PAYMENT_EVENTS_TOPIC, partitions.size)
                return
            } catch (e: WakeupException) {
                throw e
            } catch (e: KafkaException) {
                log.warn("Could not reach the payment topic, trying again: {}", e.message)
                Thread.sleep(RETRY_MS)
            }
        }
    }

    fun stop() {
        running = false
        consumer.wakeup()
    }

    private companion object {
        const val POLL_MS = 500L
        const val RETRY_MS = 5000L
    }
}
