package no.nordicbank.e2e

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

// Serves the fintech client's public key the way a real client would. Keycloak fetches it from the
// jwks.url in the realm file when it checks a client assertion, so nobody has to log in as admin to put it there.
// HTTPS with the e2e container's own certificate, which Keycloak checks against the local CA.
fun serveJwks(port: Int, jwks: String, keyStore: File, password: CharArray): HttpsServer {
    val store = KeyStore.getInstance("PKCS12").apply { keyStore.inputStream().use { load(it, password) } }
    val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
    val tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
    return HttpsServer.create(InetSocketAddress(port), 0).apply {
        httpsConfigurator = HttpsConfigurator(tls)
        createContext("/.well-known/jwks.json") { exchange ->
            val body = jwks.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(HTTP_OK, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }
}

private const val HTTP_OK = 200
