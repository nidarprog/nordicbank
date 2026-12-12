@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import com.nimbusds.jose.util.JSONObjectUtils
import java.io.File
import java.io.FileInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyStore
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

private val openBaoUrl = env("OPENBAO_URL", "https://localhost:8200")
private val keyStoreFile = env("TLS_KEYSTORE", "server.p12")
private val keyStorePassword = env("TLS_STORE_PASSWORD", "")

// The checks show that OpenBao only answers who a certificate says it is, and only with what that one's policy
// allows, and that the services run as short-lived database users OpenBao made.
internal fun openBaoChecks() {
    val withoutCertificate = HttpClient.newHttpClient()
    val withCertificate = HttpClient.newBuilder().sslContext(e2eCertificate()).build()

    check("OpenBao's UI is up") {
        withoutCertificate.send(get("/ui/"), HttpResponse.BodyHandlers.ofString()).statusCode() == 200
    }
    check("OpenBao won't log anyone in by certificate who doesn't show one") {
        withoutCertificate.send(login("e2e"), HttpResponse.BodyHandlers.ofString()).statusCode() != 200
    }
    check("e2e's certificate doesn't log it in as account-service") {
        withCertificate.send(login("account-service"), HttpResponse.BodyHandlers.ofString()).statusCode() != 200
    }

    val token = token(withCertificate)
    fun status(path: String) = withCertificate.send(get(path, token), HttpResponse.BodyHandlers.ofString())
        .statusCode()
    check("e2e logs in with its certificate and reads the test users' passwords") {
        status("/v1/secret/data/test-users") == 200
    }
    check("e2e can't read Keycloak's secrets or get account-service's database user") {
        status("/v1/secret/data/keycloak/admin") == 403 && status("/v1/database/creds/account-service") == 403
    }

    val database = JSONObjectUtils.parse(
        withCertificate.send(get("/v1/database/creds/e2e", token), HttpResponse.BodyHandlers.ofString()).body(),
    )
    val user = (database["data"] as Map<*, *>)["username"] as String
    val password = (database["data"] as Map<*, *>)["password"] as String
    check("the services work as database users from OpenBao, and the fixed users can't log in") {
        connect(user, password).use { connection ->
            val rows = connection.createStatement().executeQuery(
                "SELECT DISTINCT datname, usename FROM pg_stat_activity WHERE datname IN ('accounts', 'ledger')",
            )
            val services = generateSequence { if (rows.next()) rows.getString(1) to rows.getString(2) else null }
                .toList()
            val fixedCanLogIn = connection.createStatement().executeQuery(
                "SELECT count(*) FROM pg_roles WHERE rolname IN ('account_service', 'ledger_service') AND rolcanlogin",
            ).let {
                it.next()
                it.getInt(1)
            }
            services.map { it.first }.toSet() == setOf("accounts", "ledger") &&
                services.all { it.second.startsWith("v-") } &&
                fixedCanLogIn == 0
        }
    }
    check("a database user from OpenBao stops working when its lease is revoked") {
        withCertificate.send(post("/v1/auth/token/revoke-self", token, "{}"), HttpResponse.BodyHandlers.ofString())
        // OpenBao drops the user in the background, a moment after the token is gone.
        (1..20).any {
            try {
                connect(user, password).close()
                Thread.sleep(500)
                false
            } catch (_: SQLException) {
                true
            }
        }
    }
}

private fun token(http: HttpClient): String {
    val body = http.send(login("e2e"), HttpResponse.BodyHandlers.ofString()).body()
    return (JSONObjectUtils.parse(body)["auth"] as Map<*, *>)["client_token"] as String
}

private fun login(role: String) = post("/v1/auth/cert/login", null, """{"name":"$role"}""")

private fun get(path: String, token: String? = null) = HttpRequest.newBuilder(URI(openBaoUrl + path))
    .apply { if (token != null) header("X-Vault-Token", token) }
    .GET()
    .build()

private fun post(path: String, token: String?, json: String) = HttpRequest.newBuilder(URI(openBaoUrl + path))
    .apply { if (token != null) header("X-Vault-Token", token) }
    .POST(HttpRequest.BodyPublishers.ofString(json))
    .build()

private fun connect(user: String, password: String) = DriverManager.getConnection(
    "jdbc:postgresql://$postgresAddress/postgres",
    Properties().apply {
        setProperty("user", user)
        setProperty("password", password)
        setProperty("sslmode", "verify-full")
        setProperty("sslrootcert", "/certs/ca.crt")
    },
)

// e2e's own key and certificate, the same it serves the fintech client's keys with.
private fun e2eCertificate(): SSLContext {
    val password = keyStorePassword.toCharArray()
    val keyStore = KeyStore.getInstance("PKCS12").apply {
        FileInputStream(File(keyStoreFile)).use { load(it, password) }
    }
    val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, password) }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(null as KeyStore?)
    }
    return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
}
