@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import java.net.CookieManager
import java.net.CookiePolicy
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64

private const val GRAFANA_PUBLIC = "https://localhost:3001"
private const val GRAFANA_CALLBACK = "$GRAFANA_PUBLIC/login/generic_oauth"

// A browser's session in Grafana. Grafana has no login form: it sends the browser to Keycloak and back.
class GrafanaSession private constructor(private val http: HttpClient) {
    fun get(path: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI("$grafana$path")).GET().build(), HttpResponse.BodyHandlers.ofString())

    companion object {
        /** Logs [username] in through Keycloak. Grafana decides from the token's roles whether they get in. */
        fun logIn(username: String): GrafanaSession {
            val http = HttpClient.newBuilder()
                .cookieHandler(CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()
            val session = GrafanaSession(http)
            val start = session.get("/login/generic_oauth")
            val toKeycloak = start.headers().firstValue("Location").orElseThrow()
            val callback = KeycloakBrowser(keycloak, issuer)
                .signIn(toKeycloak, username, passwordFor(username), GRAFANA_CALLBACK)
            session.get(callback.removePrefix(GRAFANA_PUBLIC))
            return session
        }
    }
}

fun grafanaChecks() {
    check("Grafana wants a login") {
        get("$grafana/api/dashboards/uid/nordicbank").statusCode() == 401
    }
    check("Grafana's own admin password gets nobody in") {
        val login = Base64.getEncoder().encodeToString("admin:$grafanaPassword".toByteArray())
        val request = HttpRequest.newBuilder(URI("$grafana/api/user")).header("Authorization", "Basic $login").build()
        HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode() == 401
    }
    check("a customer who logs in to Keycloak still doesn't get into Grafana") {
        GrafanaSession.logIn("kari.nordmann").get("/api/user").statusCode() == 401
    }
    val drift = GrafanaSession.logIn("drift.admin")
    check("operations log in to Grafana through Keycloak and get the role from it") {
        val user = drift.get("/api/user")
        val orgs = drift.get("/api/user/orgs")
        user.statusCode() == 200 && "\"login\":\"drift.admin\"" in user.body() && "\"role\":\"Admin\"" in orgs.body()
    }
    check("Grafana reaches Prometheus and has the NordicBank dashboard") {
        val health = drift.get("/api/datasources/uid/prometheus/health")
        val dashboard = drift.get("/api/dashboards/uid/nordicbank")
        health.statusCode() == 200 && "\"OK\"" in health.body() && dashboard.statusCode() == 200
    }
}
