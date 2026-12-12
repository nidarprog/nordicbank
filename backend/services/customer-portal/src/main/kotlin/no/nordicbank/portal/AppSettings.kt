package no.nordicbank.portal

import io.ktor.server.config.ApplicationConfig
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.security.redis.RedisConnection
import java.net.URI

/** [staff] is the support app: the same backend, another Keycloak client, and only the staff's pages. */
data class OidcSettings(
    val issuer: String,
    val keycloakUrl: String,
    val clientId: String,
    val redirectUri: String,
    val staff: Boolean = false,
) {
    // Same path as the issuer, but on the address the portal can reach.
    private val internalRealm = keycloakUrl.trimEnd('/') + URI(issuer).path
    val parEndpoint = "$internalRealm/protocol/openid-connect/ext/par/request"
    val tokenEndpoint = "$internalRealm/protocol/openid-connect/token"
    val logoutEndpoint = "$internalRealm/protocol/openid-connect/logout"
    val jwksEndpoint = "$internalRealm/protocol/openid-connect/certs"
    val applicationsEndpoint = "$internalRealm/account/applications"
    val authorizationEndpoint = "$issuer/protocol/openid-connect/auth"
}

/** [url] is where the portal sends the request, [publicUrl] is what goes into the DPoP proof. */
data class ServiceUrl(val url: String, val publicUrl: String)

data class AppSettings(
    val oidc: OidcSettings,
    val accounts: ServiceUrl,
    val ledger: ServiceUrl,
    val redis: RedisConnection,
    val secureCookies: Boolean,
    // Where its keys go in Redis. The support app has its own, so it can't touch the customers' sessions.
    val keyPrefix: String = "portal",
    // Where the portal reads payment events, to tell customers when money comes in. Null leaves that out.
    val kafka: KafkaConnection? = null,
) {
    companion object {
        fun load(config: ApplicationConfig): AppSettings {
            fun value(path: String) = config.property(path).getString()
            return AppSettings(
                oidc = OidcSettings(
                    issuer = value("oidc.issuer"),
                    keycloakUrl = value("oidc.keycloakUrl"),
                    clientId = value("oidc.clientId"),
                    redirectUri = value("oidc.redirectUri"),
                    staff = value("web.staff").toBoolean(),
                ),
                accounts = ServiceUrl(value("services.accountsUrl"), value("services.accountsPublicUrl")),
                ledger = ServiceUrl(value("services.ledgerUrl"), value("services.ledgerPublicUrl")),
                redis = RedisConnection(
                    url = value("redis.url"),
                    certFile = value("redis.certFile"),
                    caFile = value("redis.caFile"),
                ),
                secureCookies = value("web.secureCookies").toBoolean(),
                keyPrefix = value("redis.keyPrefix"),
                kafka = value("kafka.bootstrapServers").takeIf { it.isNotEmpty() }?.let {
                    KafkaConnection(it, value("kafka.certFile"), value("kafka.caFile"))
                },
            )
        }
    }
}
