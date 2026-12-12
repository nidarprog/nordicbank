package no.nordicbank.kafka

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe

class KafkaConnectionTest :
    FunSpec({
        test("a client logs in with its certificate over TLS and only trusts the given CA") {
            val config = KafkaConnection("kafka:9092", "/certs/client.pem", "/certs/ca.crt").config()
            config["bootstrap.servers"] shouldBe "kafka:9092"
            config["security.protocol"] shouldBe "SSL"
            config["ssl.truststore.type"] shouldBe "PEM"
            config["ssl.truststore.location"] shouldBe "/certs/ca.crt"
            config["ssl.keystore.type"] shouldBe "PEM"
            config["ssl.keystore.location"] shouldBe "/certs/client.pem"
        }

        test("without a certificate the client only checks Kafka's") {
            val config = KafkaConnection("kafka:9092", caFile = "/certs/ca.crt").config()
            config["security.protocol"] shouldBe "SSL"
            config shouldNotContainKey "ssl.keystore.location"
        }

        test("without a CA there is no TLS") {
            KafkaConnection("localhost:9092").config() shouldNotContainKey "security.protocol"
        }
    })
