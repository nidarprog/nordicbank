package no.nordicbank.account.outbox

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainInOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import no.nordicbank.account.payment.PAYMENT_EVENTS_TOPIC
import no.nordicbank.account.payment.PaymentCommand
import no.nordicbank.account.payment.PaymentResult
import no.nordicbank.account.persistence.JooqPaymentRepository
import no.nordicbank.account.persistence.TestDatabase
import no.nordicbank.account.persistence.dockerAvailable
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.security.testing.TestImages
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.serialization.StringDeserializer
import org.testcontainers.kafka.KafkaContainer
import java.time.Duration
import java.util.UUID

class OutboxPublisherTest :
    FunSpec({
        val kari = UUID.randomUUID()
        val ola = UUID.randomUUID()

        // Leaves rows from other tests alone by marking everything already there as published first.
        fun clearOutbox() = TestDatabase.dataSource.connection.use {
            it.createStatement().use { statement ->
                statement.executeUpdate("update outbox set published_at = now() where published_at is null")
            }
        }

        suspend fun pay(times: Int): List<String> {
            val repository = JooqPaymentRepository(TestDatabase.dataSource)
            val from = TestDatabase.newAccount(kari, 1_000_00)
            val to = TestDatabase.newAccount(ola, 0)
            return (1..times).map {
                val key = UUID.randomUUID().toString()
                val result = repository.pay(PaymentCommand(kari, key, from, to, 1_00, "NOK", null))
                (result as PaymentResult.Created).payment.id.toString()
            }
        }

        test("stops at the first failure and sends the rest in order next time")
            .config(enabledIf = { dockerAvailable }) {
                clearOutbox()
                val paymentIds = pay(3)
                // Each payment has its event and its audit entry's copy, so six rows. The second one fails once.
                val sent = mutableListOf<String>()
                var calls = 0
                val sender = EventSender { event ->
                    calls++
                    check(calls != 2) { "broker down" }
                    if (event.topic == PAYMENT_EVENTS_TOPIC) sent += event.key
                }
                val publisher = OutboxPublisher(TestDatabase.dataSource, sender)

                publisher.publishBatch() shouldBe 1
                publisher.publishBatch() shouldBe 5
                publisher.publishBatch() shouldBe 0

                sent shouldBe paymentIds
            }

        test("sends nothing while another instance is sending, then takes over in order")
            .config(enabledIf = { dockerAvailable }) {
                clearOutbox()
                val paymentIds = pay(2)
                val sent = mutableListOf<String>()
                val sender = EventSender { event -> if (event.topic == PAYMENT_EVENTS_TOPIC) sent += event.key }
                val publisher = OutboxPublisher(TestDatabase.dataSource, sender)

                // The other instance, in the middle of a batch.
                TestDatabase.dataSource.connection.use { other ->
                    other.autoCommit = false
                    other.createStatement().use { it.execute("select pg_advisory_xact_lock(7103018)") }
                    publisher.publishBatch() shouldBe 0
                    other.rollback()
                }

                publisher.publishBatch() shouldBe 4
                sent shouldBe paymentIds
            }

        test("events reach Kafka with key and headers").config(enabledIf = { dockerAvailable }) {
            KafkaContainer(TestImages.KAFKA).use { kafka ->
                kafka.start()
                clearOutbox()
                val paymentIds = pay(2)

                KafkaEventSender(KafkaConnection(kafka.bootstrapServers)).use { sender ->
                    OutboxPublisher(TestDatabase.dataSource, sender).publishBatch() shouldBe 4
                }

                val consumer = KafkaConsumer(
                    mapOf<String, Any>(
                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers,
                        ConsumerConfig.GROUP_ID_CONFIG to "test",
                        ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
                    ),
                    StringDeserializer(),
                    StringDeserializer(),
                )
                consumer.use {
                    it.subscribe(listOf(PAYMENT_EVENTS_TOPIC))
                    val records = buildList {
                        repeat(20) { _ -> if (size < 2) addAll(it.poll(Duration.ofMillis(500))) }
                    }
                    records.map { record -> record.key() } shouldContainInOrder paymentIds
                    val first = records.first()
                    String(first.headers().lastHeader("event-type").value()) shouldBe "PaymentCompleted"
                    UUID.fromString(String(first.headers().lastHeader("event-id").value()))
                    first.value() shouldContain paymentIds.first()
                }
            }
        }
    })
