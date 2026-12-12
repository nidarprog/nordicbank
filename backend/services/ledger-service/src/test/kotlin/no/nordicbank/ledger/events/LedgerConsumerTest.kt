package no.nordicbank.ledger.events

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.ledger.persistence.JooqLedgerRepository
import no.nordicbank.ledger.persistence.TestDatabase
import no.nordicbank.ledger.persistence.dockerAvailable
import no.nordicbank.security.testing.TestImages
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.testcontainers.kafka.KafkaContainer
import java.time.Duration
import java.util.UUID
import kotlin.concurrent.thread

private fun ConsumerRecord<String, String>.header(name: String) =
    headers().lastHeader(name)?.value()?.let { String(it) }

private fun deadLetters(bootstrapServers: String): List<ConsumerRecord<String, String>> = KafkaConsumer(
    mapOf<String, Any>(
        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrapServers,
        ConsumerConfig.GROUP_ID_CONFIG to "dlt-reader",
        ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
    ),
    StringDeserializer(),
    StringDeserializer(),
).use { consumer ->
    consumer.subscribe(listOf(PAYMENT_EVENTS_DLT))
    val found = mutableListOf<ConsumerRecord<String, String>>()
    repeat(20) { if (found.size < 2) found += consumer.poll(Duration.ofMillis(500)) }
    found.sortedBy { it.header(DLT_ORIGINAL_OFFSET)?.toLong() }
}

/** Real Kafka and PostgreSQL: redelivered and broken events must not change the books or stop the rest. */
class LedgerConsumerTest :
    FunSpec({
        test("an event sent twice is booked once, and the ones that can't be booked go to the dead letter topic")
            .config(enabledIf = { dockerAvailable }) {
                KafkaContainer(TestImages.KAFKA).use { kafka ->
                    kafka.start()
                    AdminClient.create(mapOf<String, Any>("bootstrap.servers" to kafka.bootstrapServers)).use {
                        val topics = listOf(NewTopic(PAYMENT_EVENTS_TOPIC, 3, 1), NewTopic(PAYMENT_EVENTS_DLT, 3, 1))
                        it.createTopics(topics).all().get()
                    }
                    val debit = UUID.randomUUID().toString()
                    val credit = UUID.randomUUID().toString()
                    fun withAmount(amount: Long, debitIban: String = "NO9700000000001", debitId: String = debit) =
                        paymentEvent(
                            amountMinor = amount,
                            debitAccountId = debitId,
                            creditAccountId = credit,
                            debitIban = debitIban,
                            creditIban = "NO9700000000002",
                            ownerId = UUID.randomUUID().toString(),
                        )
                    val event = withAmount(12_34)
                    // Passes the handler's checks, but the database won't take an account number this long.
                    val tooLong = withAmount(5_00, "NO97" + "0".repeat(40), UUID.randomUUID().toString())
                    val after = withAmount(1_00)

                    KafkaProducer(
                        mapOf<String, Any>("bootstrap.servers" to kafka.bootstrapServers),
                        StringSerializer(),
                        StringSerializer(),
                    ).use { producer ->
                        // Same key, so all of them land on one partition in this order.
                        listOf(event, event, "{broken", tooLong, after).forEach { value ->
                            val record = ProducerRecord(PAYMENT_EVENTS_TOPIC, "payment-1", value)
                            record.headers().add("event-type", PAYMENT_COMPLETED.toByteArray())
                            producer.send(record).get()
                        }
                    }

                    val sender = KafkaDeadLetters(KafkaConnection(kafka.bootstrapServers))
                    val consumer = LedgerConsumer(
                        KafkaConnection(kafka.bootstrapServers),
                        "ledger-test",
                        PaymentEventHandler(JooqLedgerRepository(TestDatabase.dataSource)),
                        sender,
                        RetryPolicy(Duration.ofMillis(100), attemptsBeforeDeadLetter = 2),
                    )
                    val running = thread { consumer.run() }
                    fun creditBalance() = TestDatabase.long(
                        "select coalesce(sum(amount_minor), 0) from posting where account_id = '$credit'",
                    )
                    repeat(60) { if (creditBalance() != 13_34L) Thread.sleep(250) }
                    consumer.stop()
                    running.join(10_000)
                    sender.close()

                    creditBalance() shouldBe 13_34
                    TestDatabase.long("select count(*) from posting where account_id = '$debit'") shouldBe 2
                    running.isAlive shouldBe false

                    val letters = deadLetters(kafka.bootstrapServers)
                    letters.map { it.value() } shouldBe listOf("{broken", tooLong)
                    letters.map { it.header(DLT_ORIGINAL_OFFSET) } shouldBe listOf("2", "3")
                    letters.forEach {
                        it.key() shouldBe "payment-1"
                        it.header("event-type") shouldBe PAYMENT_COMPLETED
                        it.header(DLT_ORIGINAL_TOPIC) shouldBe PAYMENT_EVENTS_TOPIC
                    }
                    letters[0].header(DLT_REASON).orEmpty() shouldStartWith "invalid event"
                    letters[1].header(DLT_REASON) shouldBe "database refused it, 22001"
                }
            }
    })
