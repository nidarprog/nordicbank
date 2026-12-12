package no.nordicbank.security.redis

import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.SslOptions
import java.io.File

// Where Redis is, the client's certificate and the CA that signed Redis's. Every service has its own certificate,
// and Redis logs it in as the user named in it, whose ACLs decide which keys and commands it may use.
// [certFile] is a PEM file with the key and the certificate. A rediss:// URL uses TLS, and with [caFile] the
// client only trusts that CA.
class RedisConnection(val url: String, val certFile: String = "", val caFile: String = "") {
    fun client(): RedisClient {
        val client = RedisClient.create(RedisURI.create(url))
        if (caFile.isNotEmpty() || certFile.isNotEmpty()) {
            val ssl = SslOptions.builder().jdkSslProvider()
            if (caFile.isNotEmpty()) ssl.trustManager(File(caFile))
            if (certFile.isNotEmpty()) ssl.keyManager(File(certFile), File(certFile), null)
            client.options = ClientOptions.builder().sslOptions(ssl.build()).build()
        }
        return client
    }

    override fun toString() = "RedisConnection($url, cert=${certFile.ifEmpty { "none" }})"
}
