package no.nordicbank.portal.session

import com.nimbusds.jose.util.Base64URL
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import no.nordicbank.portal.oidc.RandomToken
import java.security.MessageDigest
import java.time.Duration

/** What the portal remembers between /login and /callback. */
@Serializable
data class PendingLogin(val state: String, val nonce: String, val verifier: String, val maxAge: Long? = null)

/** A logged in customer. The tokens never leave the server; the browser only has the session id. */
@Serializable
data class Session(
    val subject: String,
    val name: String,
    // One access token per service, each with only that service as audience.
    val accountToken: String,
    val ledgerToken: String,
    val refreshToken: String,
    val accessExpiresAt: Long,
    // Thumbprint of the DPoP key the access token is bound to. A restart makes a new key.
    val boundTo: String,
    // For Keycloak's account API, to see and withdraw consents. Nothing else.
    val appsToken: String,
)

/**
 * Session and login state in the [SessionStore]. Only a hash of the id is used as the key,
 * so ids can't be read back out of Redis and used as cookies.
 */
class Sessions(private val store: SessionStore, private val prefix: String = "portal") {
    suspend fun startLogin(pending: PendingLogin): String = newId().also {
        store.put(key(LOGIN, it), Json.encodeToString(pending), LOGIN_TTL)
    }

    /** One use only: a second callback with the same login id finds nothing. */
    suspend fun finishLogin(id: String): PendingLogin? =
        store.take(key(LOGIN, id))?.let { Json.decodeFromString<PendingLogin>(it) }

    suspend fun create(session: Session): String = newId().also { save(it, session) }

    // A session saved by an older version of the portal doesn't fit any more. The customer logs in again.
    suspend fun find(id: String): Session? = store.get(key(SESSION, id), SESSION_IDLE)?.let {
        try {
            Json.decodeFromString<Session>(it)
        } catch (_: SerializationException) {
            null
        }
    }

    suspend fun save(id: String, session: Session) {
        store.put(key(SESSION, id), Json.encodeToString(session), SESSION_IDLE)
    }

    suspend fun end(id: String) {
        store.delete(key(SESSION, id))
    }

    suspend fun isHealthy() = store.isHealthy()

    private fun newId() = RandomToken.next()

    private fun key(kind: String, id: String) =
        "$prefix:$kind:" + Base64URL.encode(MessageDigest.getInstance("SHA-256").digest(id.toByteArray()))

    companion object {
        val LOGIN_TTL: Duration = Duration.ofMinutes(5)

        // Same as Keycloak's SSO idle timeout.
        val SESSION_IDLE: Duration = Duration.ofMinutes(30)
        private const val LOGIN = "login"
        private const val SESSION = "session"
    }
}
