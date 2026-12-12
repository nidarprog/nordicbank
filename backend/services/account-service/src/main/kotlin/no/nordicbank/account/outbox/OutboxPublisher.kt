package no.nordicbank.account.outbox

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import no.nordicbank.kafka.KafkaConnection
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringSerializer
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

private val log = LoggerFactory.getLogger(OutboxPublisher::class.java)

// The advisory lock the instance that sends holds while it sends a batch.
private const val PUBLISH_LOCK = 7_103_018L

// Blocks until the broker has the event, or throws.
fun interface EventSender {
    fun send(event: OutboxEvent)
}

class KafkaEventSender(connection: KafkaConnection) :
    EventSender,
    AutoCloseable {
    private val producer = KafkaProducer<String, String>(
        connection.config() + mapOf(
            ProducerConfig.CLIENT_ID_CONFIG to "account-service-outbox",
            ProducerConfig.ACKS_CONFIG to "all",
            ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG to true,
            ProducerConfig.MAX_BLOCK_MS_CONFIG to TIMEOUT_MS,
            ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG to TIMEOUT_MS,
            ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG to TIMEOUT_MS * 2,
            ProducerConfig.LINGER_MS_CONFIG to 0,
        ),
        StringSerializer(),
        StringSerializer(),
    )

    override fun send(event: OutboxEvent) {
        val record = ProducerRecord(event.topic, event.key, event.payload).apply {
            headers().add("event-id", event.eventId.toString().toByteArray())
            headers().add("event-type", event.type.toByteArray())
        }
        producer.send(record).get(TIMEOUT_MS * 2L, TimeUnit.MILLISECONDS)
    }

    override fun close() = producer.close()

    private companion object {
        const val TIMEOUT_MS = 10_000
    }
}

/**
 * Sends committed outbox rows to Kafka in insert order and marks them as published.
 *
 * Delivery is at least once: if the service dies after Kafka took an event but before the row was marked,
 * the event is sent again. Consumers deduplicate on the event-id header.
 */
class OutboxPublisher(
    private val dataSource: DataSource,
    private val sender: EventSender,
    private val batchSize: Int = 100,
) {
    // Returns how many events were published. Stops at the first failure so order is kept.
    fun publishBatch(): Int = dataSource.connection.use { connection ->
        DSL.using(connection, SQLDialect.POSTGRES).transactionResult { config ->
            val dsl = config.dsl()
            // One instance sends at a time, or two could each take a batch and send them out of order. The
            // others find the lock taken and try again on their next round, so one takes over if this one stops.
            val leader = dsl.fetchValue("select pg_try_advisory_xact_lock(?)", PUBLISH_LOCK) as Boolean
            if (!leader) return@transactionResult 0
            val columns = listOf(
                Outbox.id,
                Outbox.eventId,
                Outbox.topic,
                Outbox.key,
                Outbox.type,
                Outbox.payload,
                Outbox.traceparent,
            )
            val pending = dsl.select(columns)
                .from(Outbox.table)
                .where(Outbox.publishedAt.isNull)
                .orderBy(Outbox.id)
                .limit(batchSize)
                .fetch {
                    it[Outbox.id] to OutboxEvent(
                        it[Outbox.eventId],
                        it[Outbox.topic],
                        it[Outbox.key],
                        it[Outbox.type],
                        it[Outbox.payload].data(),
                        it[Outbox.traceparent],
                    )
                }

            val sent = mutableListOf<Long>()
            for ((rowId, event) in pending) {
                // In the trace of the request that made the event. The agent's Kafka instrumentation puts it in
                // the record's headers, so the ledger carries on with it too.
                val result = runCatching {
                    TraceContext.continued(event.traceparent, "outbox send") { sender.send(event) }
                }
                if (result.isFailure) {
                    log.warn("Could not publish event {}: {}", event.eventId, result.exceptionOrNull()?.message)
                    break
                }
                sent += rowId
            }
            if (sent.isNotEmpty()) {
                dsl.update(Outbox.table)
                    .set(Outbox.publishedAt, OffsetDateTime.now())
                    .where(Outbox.id.`in`(sent))
                    .execute()
            }
            sent.size
        }
    }

    /** Rows not sent yet. Grows while Kafka is down. Null if the database can't be asked. */
    fun pending(): Long? = runCatching {
        dataSource.connection.use { connection ->
            DSL.using(connection, SQLDialect.POSTGRES).fetchCount(Outbox.table, Outbox.publishedAt.isNull).toLong()
        }
    }.getOrNull()

    fun start(scope: CoroutineScope, pollMillis: Long = 500): Job = scope.launch(Dispatchers.IO) {
        while (isActive) {
            val published = runCatching { publishBatch() }.getOrElse {
                log.warn("Outbox run failed: {}", it.message)
                0
            }
            if (published == 0) delay(pollMillis)
        }
    }
}
