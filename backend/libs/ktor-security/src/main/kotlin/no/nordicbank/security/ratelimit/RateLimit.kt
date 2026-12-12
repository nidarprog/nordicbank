package no.nordicbank.security.ratelimit

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.auth.AuthenticationChecked
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.nordicbank.security.redis.RedisConnection
import no.nordicbank.service.Metrics
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** At most [requests] in each [window]. [name] keeps the counters of different rules apart. */
data class RateRule(val name: String, val requests: Int, val window: Duration)

data class RateDecision(val allowed: Boolean, val retryAfterSeconds: Long)

interface RateLimiter {
    /** Counts one request for [key] under [rule], and says whether it is still within the rule. */
    suspend fun hit(rule: RateRule, key: String): RateDecision
}

/**
 * Fixed windows counted in Redis, so every instance of a service shares the count. The window's number is in
 * the key, so a new window starts from zero without anything having to be reset.
 *
 * If Redis can't be reached the request is let through and a warning is logged. Rate limiting is there to
 * slow down abuse, and the DPoP check that runs before it already needs Redis.
 */
class RedisRateLimiter(
    redis: RedisConnection,
    private val prefix: String = "ratelimit",
    private val clock: Clock = Clock.systemUTC(),
) : RateLimiter,
    AutoCloseable {
    private val log = LoggerFactory.getLogger(RedisRateLimiter::class.java)
    private val client = redis.client()
    private val connection by lazy { client.connect() }

    override suspend fun hit(rule: RateRule, key: String): RateDecision = withContext(Dispatchers.IO) {
        val window = rule.window.toMillis()
        val now = clock.millis()
        val index = now / window
        val retryAfter = retryAfterSeconds(index, window, now)
        try {
            val commands = connection.sync()
            val counter = "$prefix:${rule.name}:$key:$index"
            val count = commands.incr(counter)
            // Every time, not only on the first hit, so a counter can't be left without an expiry.
            commands.pexpire(counter, window)
            RateDecision(count <= rule.requests, retryAfter)
        } catch (e: io.lettuce.core.RedisException) {
            log.warn("Rate limit not checked, Redis failed: {}", e.message)
            RateDecision(true, 0)
        }
    }

    override fun close() {
        client.shutdown()
    }
}

private const val MILLIS_PER_SECOND = 1000L

// Whole seconds until the window ends, rounded up.
private fun retryAfterSeconds(index: Long, window: Long, now: Long) =
    ((index + 1) * window - now + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND

/** For tests and single-instance use. */
class InMemoryRateLimiter(private val clock: Clock = Clock.systemUTC()) : RateLimiter {
    private val counters = ConcurrentHashMap<String, AtomicInteger>()

    override suspend fun hit(rule: RateRule, key: String): RateDecision {
        val window = rule.window.toMillis()
        val now = clock.millis()
        val index = now / window
        val count = counters.computeIfAbsent("${rule.name}:$key:$index") { AtomicInteger() }.incrementAndGet()
        val retryAfter = retryAfterSeconds(index, window, now)
        return RateDecision(count <= rule.requests, retryAfter)
    }
}

/** Answers 429 with Retry-After and returns false when [key] is over [rule]. */
suspend fun ApplicationCall.withinRateLimit(limiter: RateLimiter, rule: RateRule, key: String): Boolean {
    val decision = limiter.hit(rule, key)
    if (!decision.allowed) {
        Metrics.count("nordicbank.ratelimit.refused", "Requests refused with 429", "rule" to rule.name)
        response.header(HttpHeaders.RetryAfter, decision.retryAfterSeconds.toString())
        respondText("""{"error":"rate_limited"}""", ContentType.Application.Json, HttpStatusCode.TooManyRequests)
    }
    return decision.allowed
}

/** Requests per minute for one customer. Writes are anything but GET. */
data class RateLimitSettings(val readsPerMinute: Int = DEFAULT_READS, val writesPerMinute: Int = DEFAULT_WRITES) {
    val reads get() = RateRule("reads", readsPerMinute, Duration.ofMinutes(1))
    val writes get() = RateRule("writes", writesPerMinute, Duration.ofMinutes(1))

    companion object {
        /** From rateLimit.readsPerMinute and rateLimit.writesPerMinute, with the defaults if not set. */
        fun load(config: ApplicationConfig) = RateLimitSettings(
            readsPerMinute = config.propertyOrNull("rateLimit.readsPerMinute")?.getString()?.toInt() ?: DEFAULT_READS,
            writesPerMinute = config.propertyOrNull("rateLimit.writesPerMinute")?.getString()?.toInt()
                ?: DEFAULT_WRITES,
        )
    }
}

private const val DEFAULT_READS = 120
private const val DEFAULT_WRITES = 20

class SubjectRateLimitConfig {
    var limiter: RateLimiter = InMemoryRateLimiter()
    var settings: RateLimitSettings = RateLimitSettings()
}

/**
 * Counts every authenticated request against the token's subject, reads and writes apart. It runs right
 * after the token and DPoP proof are checked, before the route, so refused requests count too.
 */
val SubjectRateLimit = createRouteScopedPlugin("SubjectRateLimit", ::SubjectRateLimitConfig) {
    val limiter = pluginConfig.limiter
    val reads = pluginConfig.settings.reads
    val writes = pluginConfig.settings.writes
    on(AuthenticationChecked) { call ->
        val subject = call.principal<JWTPrincipal>()?.payload?.subject ?: return@on
        val rule = if (call.request.local.method == HttpMethod.Get) reads else writes
        call.withinRateLimit(limiter, rule, subject)
    }
}
