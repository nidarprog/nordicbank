package no.nordicbank.kafka

import org.apache.kafka.clients.CommonClientConfigs
import org.apache.kafka.common.config.SslConfigs

// Where Kafka is, the client's certificate and the CA that signed Kafka's. Every client has its own certificate,
// and the name in it is the user Kafka's ACLs know. [certFile] is a PEM file with the key and the certificate.
// With [caFile] the connection uses TLS and only trusts that CA. Without either the client connects in plain
// text, which only works against a broker with a plaintext listener, like the one the Testcontainers tests start.
class KafkaConnection(val bootstrapServers: String, val certFile: String = "", val caFile: String = "") {
    fun config(): Map<String, Any> = buildMap {
        put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
        if (caFile.isNotEmpty()) {
            put(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, "SSL")
            put(SslConfigs.SSL_TRUSTSTORE_TYPE_CONFIG, PEM)
            put(SslConfigs.SSL_TRUSTSTORE_LOCATION_CONFIG, caFile)
        }
        if (certFile.isNotEmpty()) {
            put(SslConfigs.SSL_KEYSTORE_TYPE_CONFIG, PEM)
            put(SslConfigs.SSL_KEYSTORE_LOCATION_CONFIG, certFile)
        }
    }

    override fun toString() = "KafkaConnection($bootstrapServers, cert=${certFile.ifEmpty { "none" }})"

    companion object {
        private const val PEM = "PEM"

        // KAFKA_BOOTSTRAP_SERVERS, KAFKA_CERT_FILE and KAFKA_CA_FILE, for the tools that don't use Ktor's config.
        fun fromEnv(defaultBootstrap: String) = KafkaConnection(
            System.getenv("KAFKA_BOOTSTRAP_SERVERS") ?: defaultBootstrap,
            System.getenv("KAFKA_CERT_FILE").orEmpty(),
            System.getenv("KAFKA_CA_FILE").orEmpty(),
        )
    }
}
