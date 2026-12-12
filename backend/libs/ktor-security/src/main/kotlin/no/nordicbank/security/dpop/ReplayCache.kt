package no.nordicbank.security.dpop

import io.lettuce.core.SetArgs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.nordicbank.security.redis.RedisConnection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

interface ReplayCache {
    /** True the first time [key] is seen within [ttl], false after that. */
    suspend fun firstUse(key: String, ttl: Duration): Boolean

    suspend fun isHealthy(): Boolean
}

class RedisReplayCache(redis: RedisConnection) :
    ReplayCache,
    AutoCloseable {
    private val client = redis.client()
    private val connection by lazy { client.connect() }

    override suspend fun firstUse(key: String, ttl: Duration): Boolean = withContext(Dispatchers.IO) {
        // SET NX is atomic, so two requests racing with the same proof cannot both succeed.
        connection.sync().set("dpop:jti:$key", "1", SetArgs().nx().px(ttl.toMillis())) == "OK"
    }

    override suspend fun isHealthy(): Boolean = withContext(Dispatchers.IO) {
        runCatching { connection.sync().ping() == "PONG" }.getOrDefault(false)
    }

    override fun close() {
        client.shutdown()
    }
}

/** For tests and single-instance use. */
class InMemoryReplayCache(private val clock: Clock = Clock.systemUTC()) : ReplayCache {
    private val seen = ConcurrentHashMap<String, Instant>()

    override suspend fun firstUse(key: String, ttl: Duration): Boolean {
        val now = clock.instant()
        seen.entries.removeIf { it.value.isBefore(now) }
        return seen.putIfAbsent(key, now.plus(ttl)) == null
    }

    override suspend fun isHealthy() = true
}
