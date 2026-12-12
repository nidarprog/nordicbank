@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import com.nimbusds.jose.util.JSONObjectUtils
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyStore
import java.time.Instant
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

// The services push their metrics to Prometheus every 15 seconds, and Grafana reads them from there. Runs after
// the payment, rate limit and tracing checks, so there is something to count.
fun metricsChecks() {
    check("Prometheus has the payments account-service made") {
        waitFor("""sum(nordicbank_payments_total{outcome="done"})""") { it > 0 }
    }
    check("Prometheus has the requests the rate limit refused") {
        waitFor("sum(nordicbank_ratelimit_refused_total)") { it > 0 }
    }
    check("all three services send their HTTP metrics") {
        waitFor("count(count by (job) (http_server_request_duration_seconds_count))") { it >= 3 }
    }
    check("Prometheus only lets in a client with a certificate from the local CA") {
        runCatching { plain.send(query("up"), HttpResponse.BodyHandlers.ofString()) }.isFailure
    }
    grafanaChecks()
    // The ledger checks put a broken event on the dead letter topic, so that alert should fire and be mailed.
    check("the dead letter alert reaches the operations mailbox") { waitForMail("Hendelser på dead letter topic") }
}

// Grafana checks the rules once a minute and waits 10 seconds before it sends, so this waits up to 3 minutes.
private fun waitForMail(alert: String): Boolean {
    val deadline = Instant.now().plusSeconds(180)
    while (Instant.now().isBefore(deadline)) {
        if (mails().any { (subject, to) -> alert in subject && "drift@nordicbank.local" in to }) return true
        Thread.sleep(5000)
    }
    println("  mails so far: ${mails()}")
    return false
}

// Subject and recipients of the mails in Mailpit, newest first.
private fun mails(): List<Pair<String, List<String>>> {
    val response = get("$mailpit/api/v1/messages?limit=50")
    if (response.statusCode() != 200) return emptyList()
    return (JSONObjectUtils.parse(response.body())["messages"] as List<*>).map { it as Map<*, *> }.map { mail ->
        val to = (mail["To"] as List<*>).map { (it as Map<*, *>)["Address"] as String }
        mail["Subject"] as String to to
    }
}

// Uses the e2e container's own certificate, which is on Prometheus's list.
private val withCertificate: HttpClient by lazy {
    val password = tlsStorePassword.toCharArray()
    val store = KeyStore.getInstance("PKCS12").apply { File(tlsKeyStore).inputStream().use { load(it, password) } }
    val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
    val tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
    HttpClient.newBuilder().sslContext(tls).build()
}

private val plain = HttpClient.newHttpClient()

private fun query(promql: String) =
    HttpRequest.newBuilder(URI("$prometheus/api/v1/query?query=${URLEncoder.encode(promql, Charsets.UTF_8)}"))
        .GET()
        .build()

// The value of a query that gives one number, or null when there is nothing yet.
private fun value(promql: String): Double? {
    val response = withCertificate.send(query(promql), HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() != 200) return null
    val data = JSONObjectUtils.parse(response.body())["data"] as Map<*, *>
    val first = (data["result"] as List<*>).firstOrNull() as Map<*, *>?
    return first?.let { ((it["value"] as List<*>)[1] as String).toDouble() }
}

// A new value shows up within one export, so this waits up to 45 seconds.
private fun waitFor(promql: String, good: (Double) -> Boolean): Boolean {
    val deadline = Instant.now().plusSeconds(45)
    while (Instant.now().isBefore(deadline)) {
        if (value(promql)?.let(good) == true) return true
        Thread.sleep(2000)
    }
    println("  $promql is ${value(promql)}")
    return false
}
