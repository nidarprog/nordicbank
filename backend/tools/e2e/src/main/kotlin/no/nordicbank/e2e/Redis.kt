package no.nordicbank.e2e

import java.io.File
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

private const val GIVE_UP_MS = 5_000

// Redis only takes TLS with a client certificate from our CA, and the name in the certificate is the Redis user.
// Before this, anyone who could reach Redis could delete the DPoP replay keys and send a captured proof again,
// or throw customers out of the portal.
fun redisChecks() {
    check("Redis refuses a client without a certificate") {
        runCatching { redisAnswer("KEYS *", tls = true) }.getOrNull().isNullOrEmpty()
    }
    check("Redis refuses a connection without TLS") {
        runCatching { redisAnswer("PING", tls = false) }.getOrNull().isNullOrEmpty()
    }
}

// The first line of Redis's answer to an inline command, without a client certificate. Null when Redis hung up.
private fun redisAnswer(command: String, tls: Boolean): String? {
    val host = redisAddress.substringBeforeLast(':')
    val port = redisAddress.substringAfterLast(':').toInt()
    val socket = if (tls) {
        (trustingRedisCa().socketFactory.createSocket(host, port) as SSLSocket).apply {
            sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        }
    } else {
        Socket(host, port)
    }
    return socket.use {
        it.soTimeout = GIVE_UP_MS
        it.getOutputStream().write("$command\r\n".toByteArray())
        it.getInputStream().bufferedReader().readLine()
    }
}

private fun trustingRedisCa(): SSLContext {
    val ca = File(redisCaFile).inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("ca", ca)
    }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
    return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
}
