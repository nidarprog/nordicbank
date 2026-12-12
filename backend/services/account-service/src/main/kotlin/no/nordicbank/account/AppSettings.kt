package no.nordicbank.account

import io.ktor.server.config.ApplicationConfig
import no.nordicbank.account.support.SupportSettings
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.security.JwtSettings
import no.nordicbank.security.ratelimit.RateLimitSettings
import no.nordicbank.security.redis.RedisConnection
import no.nordicbank.service.DatabaseSettings
import no.nordicbank.service.OpenBaoDatabase
import java.time.Duration

/** Payments above [thresholdMinor] need a login no older than [maxAge]. Defaults: 10 000.00 and five minutes. */
data class StepUpSettings(val thresholdMinor: Long = DEFAULT_THRESHOLD, val maxAge: Duration = DEFAULT_MAX_AGE)

private const val DEFAULT_THRESHOLD = 1_000_000L
private val DEFAULT_MAX_AGE: Duration = Duration.ofMinutes(5)

data class AppSettings(
    val database: DatabaseSettings,
    val jwt: JwtSettings,
    val publicBaseUrl: String,
    val redis: RedisConnection,
    val kafka: KafkaConnection,
    val stepUp: StepUpSettings = StepUpSettings(),
    val rateLimit: RateLimitSettings = RateLimitSettings(),
    val support: SupportSettings = SupportSettings(),
) {
    companion object {
        fun load(config: ApplicationConfig) = AppSettings(
            database = DatabaseSettings(
                url = config.property("database.url").getString(),
                user = config.property("database.user").getString(),
                password = config.property("database.password").getString(),
                maxPoolSize = config.property("database.maxPoolSize").getString().toInt(),
                demoData = config.property("database.demoData").getString().toBoolean(),
                openBao = OpenBaoDatabase.load(config),
            ),
            jwt = JwtSettings(
                issuer = config.property("security.issuer").getString(),
                jwksUrl = config.property("security.jwksUrl").getString(),
                audience = config.property("security.audience").getString(),
            ),
            publicBaseUrl = config.property("security.publicBaseUrl").getString(),
            redis = RedisConnection(
                url = config.property("redis.url").getString(),
                certFile = config.property("redis.certFile").getString(),
                caFile = config.property("redis.caFile").getString(),
            ),
            kafka = KafkaConnection(
                bootstrapServers = config.property("kafka.bootstrapServers").getString(),
                certFile = config.property("kafka.certFile").getString(),
                caFile = config.property("kafka.caFile").getString(),
            ),
            stepUp = StepUpSettings(
                thresholdMinor = config.property("stepUp.thresholdMinor").getString().toLong(),
                maxAge = Duration.ofSeconds(config.property("stepUp.maxAgeSeconds").getString().toLong()),
            ),
            rateLimit = RateLimitSettings.load(config),
            support = SupportSettings(
                answerWithin = Duration.ofSeconds(
                    config.property("supportAccess.answerWithinSeconds").getString().toLong(),
                ),
                accessFor = Duration.ofSeconds(config.property("supportAccess.accessForSeconds").getString().toLong()),
            ),
        )
    }
}
