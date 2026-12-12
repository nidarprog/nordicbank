package no.nordicbank.ledger

import io.ktor.server.config.ApplicationConfig
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.ledger.reconcile.ReconciliationSettings
import no.nordicbank.security.JwtSettings
import no.nordicbank.security.ratelimit.RateLimitSettings
import no.nordicbank.security.redis.RedisConnection
import no.nordicbank.service.DatabaseSettings
import no.nordicbank.service.OpenBaoDatabase
import java.net.URI
import java.time.Duration

data class KafkaSettings(val connection: KafkaConnection, val groupId: String)

data class AppSettings(
    val database: DatabaseSettings,
    val jwt: JwtSettings,
    val publicBaseUrl: String,
    val redis: RedisConnection,
    val kafka: KafkaSettings,
    val reconciliation: ReconciliationSettings,
    val rateLimit: RateLimitSettings = RateLimitSettings(),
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
            kafka = KafkaSettings(
                connection = KafkaConnection(
                    bootstrapServers = config.property("kafka.bootstrapServers").getString(),
                    certFile = config.property("kafka.certFile").getString(),
                    caFile = config.property("kafka.caFile").getString(),
                ),
                groupId = config.property("kafka.groupId").getString(),
            ),
            reconciliation = ReconciliationSettings(
                issuer = config.property("security.issuer").getString(),
                tokenEndpoint = config.property("reconciliation.keycloakUrl").getString().trimEnd('/') +
                    URI(config.property("security.issuer").getString()).path + "/protocol/openid-connect/token",
                clientId = config.property("reconciliation.clientId").getString(),
                accountServiceUrl = config.property("reconciliation.accountServiceUrl").getString(),
                accountServicePublicUrl = config.property("reconciliation.accountServicePublicUrl").getString(),
                interval = Duration.ofSeconds(config.property("reconciliation.intervalSeconds").getString().toLong()),
            ),
            rateLimit = RateLimitSettings.load(config),
        )
    }
}
