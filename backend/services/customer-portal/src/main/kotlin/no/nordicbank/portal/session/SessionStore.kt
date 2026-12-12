package no.nordicbank.portal.session

import io.lettuce.core.GetExArgs
import io.lettuce.core.SetArgs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.nordicbank.security.redis.RedisConnection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** Small key-value store with expiry. Values are JSON written by [Sessions]. */
interface SessionStore {
    suspend fun put(key: String, value: String, ttl: Duration)

    /** Reads the value and pushes its expiry out to [ttl] from now, so active sessions stay alive. */
    suspend fun get(key: String, ttl: Duration): String?

    /** Reads and deletes in one step, so a value can only be used once. */
    suspend fun take(key: String): String?

    suspend fun delete(key: String)

    suspend fun isHealthy(): Boolean
}

class RedisSessionStore(redis: RedisConnection) :
    SessionStore,
    AutoCloseable {
    private val client = redis.client()
    private val connection by lazy { client.connect() }

    override suspend fun put(key: String, value: String, ttl: Duration) {
        io { set(key, value, SetArgs().px(ttl.toMillis())) }
    }

    override suspend fun get(key: String, ttl: Duration): String? = io { getex(key, GetExArgs().px(ttl.toMillis())) }

    override suspend fun take(key: String): String? = io { getdel(key) }

    override suspend fun delete(key: String) {
        io { del(key) }
    }

    override suspend fun isHealthy(): Boolean = runCatching { io { ping() } == "PONG" }.getOrDefault(false)

    override fun close() {
        client.shutdown()
    }

    private suspend fun <T> io(block: io.lettuce.core.api.sync.RedisCommands<String, String>.() -> T): T =
        withContext(Dispatchers.IO) { connection.sync().block() }
}

/** For tests. */
class InMemorySessionStore(private val clock: Clock = Clock.systemUTC()) : SessionStore {
    private data class Entry(val value: String, val expiresAt: Instant)

    private val entries = ConcurrentHashMap<String, Entry>()

    override suspend fun put(key: String, value: String, ttl: Duration) {
        entries[key] = Entry(value, clock.instant().plus(ttl))
    }

    override suspend fun get(key: String, ttl: Duration): String? {
        val entry = live(key) ?: return null
        entries[key] = entry.copy(expiresAt = clock.instant().plus(ttl))
        return entry.value
    }

    override suspend fun take(key: String): String? = live(key)?.let { entries.remove(key)?.value }

    override suspend fun delete(key: String) {
        entries.remove(key)
    }

    override suspend fun isHealthy() = true

    fun keys(): Set<String> = entries.keys.toSet()

    private fun live(key: String): Entry? = entries[key]?.takeIf { it.expiresAt.isAfter(clock.instant()) }
}
