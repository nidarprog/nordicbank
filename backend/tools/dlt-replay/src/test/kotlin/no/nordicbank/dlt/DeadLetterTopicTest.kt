package no.nordicbank.dlt

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.security.testing.TestImages
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.testcontainers.DockerClientFactory
import org.testcontainers.kafka.KafkaContainer
import java.time.Duration

private val dockerAvailable: Boolean by lazy {
    runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)
}

private const val HOME = "payments.payment-events.v1"

/** Real Kafka: what is on the dead letter topic can be listed, and one event sent back home. */
class DeadLetterTopicTest :
    FunSpec({
        test("dead letters are listed and one is sent back").config(enabledIf = { dockerAvailable }) {
            // The full build starts several Kafka containers at once, so this one sometimes doesn't come up in time.
            val container = KafkaContainer(TestImages.KAFKA)
                .withStartupTimeout(Duration.ofMinutes(3))
                .withStartupAttempts(2)
            container.use { kafka ->
                kafka.start()
                AdminClient.create(mapOf<String, Any>("bootstrap.servers" to kafka.bootstrapServers)).use {
                    it.createTopics(listOf(NewTopic(HOME, 1, 1), NewTopic("$HOME.dlt", 1, 1))).all().get()
                }
                KafkaProducer(
                    mapOf<String, Any>("bootstrap.servers" to kafka.bootstrapServers),
                    StringSerializer(),
                    StringSerializer(),
                ).use { producer ->
                    listOf("first", "second").forEach { key ->
                        val sample = deadLetter()
                        val record = ProducerRecord("$HOME.dlt", 0, key, "value of $key", sample.headers())
                        producer.send(record).get()
                    }
                }
                val topic = DeadLetterTopic(KafkaConnection(kafka.bootstrapServers), "$HOME.dlt")

                val letters = topic.list()
                letters shouldHaveSize 2
                letters.map { it.position } shouldBe listOf("0:0", "0:1")
                topic.find(0, 5).shouldBeNull()

                topic.replay(topic.find(0, 1).shouldNotBeNull())

                val home = KafkaConsumer(
                    mapOf<String, Any>(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers),
                    StringDeserializer(),
                    StringDeserializer(),
                ).use { consumer ->
                    consumer.assign(listOf(TopicPartition(HOME, 0)))
                    consumer.seekToBeginning(listOf(TopicPartition(HOME, 0)))
                    consumer.poll(Duration.ofSeconds(10)).toList()
                }
                home shouldHaveSize 1
                home[0].key() shouldBe "second"
                home[0].value() shouldBe "value of second"
                home[0].headers().lastHeader(REPLAYED_FROM).value().let { String(it) } shouldBe "$HOME.dlt/0:1"
                topic.list() shouldHaveSize 2
            }
        }
    })
