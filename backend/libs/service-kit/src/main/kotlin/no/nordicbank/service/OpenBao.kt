package no.nordicbank.service

import io.ktor.server.config.ApplicationConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.slf4j.LoggerFactory
import java.io.FileInputStream
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyStore
import java.time.Duration
import java.time.Instant
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * Where the database users come from when OpenBao makes them: OpenBao's address, the role the service logs in
 * as with its client certificate (in [keyStore]), and the role in Postgres that owns the service's tables.
 */
data class OpenBaoDatabase(
    val address: String,
    val role: String,
    val keyStore: String,
    val keyStorePassword: String,
    val ownerRole: String,
) {
    companion object {
        /** Null unless database.openBao.address is set, and then the service uses the fixed user and password. */
        fun load(config: ApplicationConfig): OpenBaoDatabase? {
            val address = config.propertyOrNull("database.openBao.address")?.getString() ?: return null
            return OpenBaoDatabase(
                address = address,
                role = config.property("database.openBao.role").getString(),
                keyStore = config.property("database.openBao.keyStore").getString(),
                keyStorePassword = config.property("database.openBao.keyStorePassword").getString(),
                ownerRole = config.property("database.openBao.ownerRole").getString(),
            )
        }
    }
}

/** A database user OpenBao made, and how long it has before OpenBao drops it. */
data class DatabaseCredentials(val user: String, val password: String, val lease: Duration)

/**
 * Talks to OpenBao over HTTPS. Logs in with the service's own client certificate (the cert auth method), so the
 * service needs no password to get its passwords. The token is kept until shortly before it runs out, and a new
 * login is made if OpenBao turns it away. When OpenBao is slow or restarting, which happens when the whole stack
 * starts at once, the call is tried again a few times before the service gives up.
 */
class OpenBao(private val address: String, private val role: String, keyStore: String, keyStorePassword: String) {
    private val http = HttpClient.newBuilder()
        .sslContext(clientCertificate(keyStore, keyStorePassword.toCharArray()))
        .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS))
        .build()

    private var token: String? = null
    private var tokenUntil: Instant = Instant.MIN

    fun databaseCredentials(databaseRole: String): DatabaseCredentials {
        val response = retryingIo(ATTEMPTS, FIRST_WAIT) { call("GET", "/v1/database/creds/$databaseRole", null) }
        val data = response.getValue("data").jsonObject
        return DatabaseCredentials(
            user = data.getValue("username").jsonPrimitive.content,
            password = data.getValue("password").jsonPrimitive.content,
            lease = Duration.ofSeconds(response.getValue("lease_duration").jsonPrimitive.long),
        )
    }

    /**
     * Encrypts each value with the transit [key], derived for the context that goes with it. The same value and
     * context always give the same ciphertext, so a unique column still works on it. Results come in the same order.
     */
    fun encrypt(key: String, items: List<Pair<String, String>>): List<String> = transit(
        "encrypt",
        key,
        items.map { (context, value) ->
            mapOf(
                "context" to b64(context),
                "plaintext" to b64(value),
            )
        },
    )
        .map { it.getValue("ciphertext").jsonPrimitive.content }

    /** The other way: each ciphertext back to its value, with the context it was encrypted with. */
    fun decrypt(key: String, items: List<Pair<String, String>>): List<String> = transit(
        "decrypt",
        key,
        items.map { (context, value) ->
            mapOf("context" to b64(context), "ciphertext" to value)
        },
    )
        .map { String(Base64.getDecoder().decode(it.getValue("plaintext").jsonPrimitive.content)) }

    // One call for the whole batch. If OpenBao can't do one of them, none are used.
    private fun transit(operation: String, key: String, batch: List<Map<String, String>>): List<JsonObject> {
        if (batch.isEmpty()) return emptyList()
        val input = JsonArray(batch.map { item -> JsonObject(item.mapValues { JsonPrimitive(it.value) }) })
        val body = JsonObject(mapOf("batch_input" to input)).toString()
        val response = retryingIo(ATTEMPTS, FIRST_WAIT) { call("POST", "/v1/transit/$operation/$key", body) }
        val results = response.getValue("data").jsonObject.getValue("batch_results").jsonArray.map { it.jsonObject }
        check(results.size == batch.size && results.none { "error" in it }) { "OpenBao could not $operation with $key" }
        return results
    }

    @Synchronized
    private fun currentToken(): String {
        val now = Instant.now()
        token?.takeIf { now.isBefore(tokenUntil) }?.let { return it }
        val request = HttpRequest.newBuilder(URI("$address/v1/auth/cert/login"))
            .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .POST(HttpRequest.BodyPublishers.ofString("""{"name":"$role"}"""))
            .build()
        val auth = send(request).ok("/v1/auth/cert/login").getValue("auth").jsonObject
        val lease = Duration.ofSeconds(auth.getValue("lease_duration").jsonPrimitive.long)
        return auth.getValue("client_token").jsonPrimitive.content.also {
            token = it
            tokenUntil = now.plus(lease.dividedBy(2))
        }
    }

    @Synchronized
    private fun forgetToken() {
        token = null
    }

    // A token OpenBao no longer takes, after a restart for example, gets one new login.
    private fun call(method: String, path: String, json: String?): JsonObject {
        fun request() = HttpRequest.newBuilder(URI(address + path))
            .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .header("X-Vault-Token", currentToken())
            .method(
                method,
                json?.let {
                    HttpRequest.BodyPublishers.ofString(it)
                } ?: HttpRequest.BodyPublishers.noBody(),
            )
            .build()
        val first = send(request())
        if (first.status != HTTP_FORBIDDEN) return first.ok(path)
        forgetToken()
        return send(request()).ok(path)
    }

    private class Answer(val status: Int, val body: JsonObject) {
        fun ok(path: String): JsonObject {
            check(status == HTTP_OK) { "OpenBao answered $status to $path" }
            return body
        }
    }

    private fun send(request: HttpRequest): Answer {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        // 5xx means OpenBao is starting or sealed, so it is worth asking again. Anything else is a real answer.
        if (response.statusCode() >= HTTP_SERVER_ERROR) {
            throw IOException("OpenBao answered ${response.statusCode()} to ${request.uri().path}")
        }
        val body = runCatching {
            Json.parseToJsonElement(response.body()).jsonObject
        }.getOrDefault(JsonObject(emptyMap()))
        return Answer(response.statusCode(), body)
    }

    private fun b64(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray())

    private companion object {
        const val TIMEOUT_SECONDS = 10L
        const val HTTP_OK = 200
        const val HTTP_FORBIDDEN = 403
        const val HTTP_SERVER_ERROR = 500
        const val ATTEMPTS = 6
        val FIRST_WAIT: Duration = Duration.ofSeconds(2)

        // The service's own key and certificate for the TLS handshake. The local CA comes from the JVM's truststore.
        fun clientCertificate(path: String, password: CharArray): SSLContext {
            val keyStore = KeyStore.getInstance("PKCS12").apply { FileInputStream(path).use { load(it, password) } }
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, password)
            }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(null as KeyStore?)
            }
            return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
        }
    }
}

private val log = LoggerFactory.getLogger(OpenBao::class.java)

/**
 * Runs [block] until it works or [attempts] tries have failed, and waits twice as long after each failure.
 * Only IO errors (timeouts, refused connections, 5xx) are tried again; the last one is thrown as it is.
 */
internal fun <T> retryingIo(
    attempts: Int,
    firstWait: Duration,
    sleep: (Duration) -> Unit = { Thread.sleep(it.toMillis()) },
    block: () -> T,
): T {
    var wait = firstWait
    repeat(attempts - 1) { attempt ->
        try {
            return block()
        } catch (e: IOException) {
            log.warn(
                "OpenBao call failed ({}), try {} of {}, next in {} s",
                e.message,
                attempt + 1,
                attempts,
                wait.seconds,
            )
            sleep(wait)
            wait = wait.multipliedBy(2)
        }
    }
    return block()
}
