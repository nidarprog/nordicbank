@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import com.nimbusds.jose.util.JSONObjectUtils
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

// The services send their traces to Jaeger. A payment is one trace: the request to account-service, the outbox
// sending the event to Kafka a moment later, and the ledger booking it. e2e starts the trace itself with a
// traceparent header, so it knows which one to look for.
fun tracingChecks(kari: Customer) {
    val traceId = HexFormat.of().formatHex(ByteArray(16).also { SecureRandom().nextBytes(it) })
    val parent = HexFormat.of().formatHex(ByteArray(8).also { SecureRandom().nextBytes(it) })
    val payment = payment(KARI_CHECKING, OLA_CHECKING, "1.00")
    val paid = pay(kari, UUID.randomUUID().toString(), payment, "00-$traceId-$parent-01")
    check("a payment sent with a traceparent is made") { paid.statusCode() == 201 }

    val trace = waitForTrace(traceId)
    check("the payment's trace has the request, the outbox sending it to Kafka, and the ledger booking it") {
        trace.complete
    }
    check("health checks are not traced, so they don't bury the payments") {
        val since = Instant.now().minusSeconds(600)
        listOf("account-service", "ledger-service", "customer-portal").none { healthTraced(it, since) }
    }
    check("Jaeger only takes traces from a client with a certificate from the local CA") {
        val request = HttpRequest.newBuilder(URI("$jaegerOtlp/v1/traces"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"resourceSpans":[]}"""))
            .build()
        runCatching { HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()) }.isFailure
    }
}

// Docker has asked each service for /health/ready every few seconds since it started.
private fun healthTraced(service: String, since: Instant): Boolean {
    val query = listOf(
        "query.service_name" to service,
        "query.operation_name" to "GET /health/ready",
        "query.start_time_min" to since.toString(),
        "query.start_time_max" to Instant.now().plusSeconds(60).toString(),
    ).joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, Charsets.UTF_8)}" }
    return get("$jaeger/api/v3/traces?$query").statusCode() == 200
}

private data class Trace(val services: Set<String>, val spans: Set<String>) {
    val complete get() = services.containsAll(listOf("account-service", "ledger-service")) && "outbox send" in spans
}

// Each service sends its spans every few seconds, on its own, so this waits up to 30 seconds for all of them.
private fun waitForTrace(traceId: String): Trace {
    val deadline = Instant.now().plusSeconds(30)
    var trace = Trace(emptySet(), emptySet())
    while (!trace.complete && Instant.now().isBefore(deadline)) {
        Thread.sleep(1000)
        trace = findTrace(traceId)
    }
    if (!trace.complete) println("  trace so far: $trace")
    return trace
}

// Jaeger's API v3 answers with the trace as OTLP JSON: spans grouped by the service that sent them.
private fun findTrace(traceId: String): Trace {
    val response = get("$jaeger/api/v3/traces/$traceId")
    if (response.statusCode() != 200) return Trace(emptySet(), emptySet())
    val result = JSONObjectUtils.parse(response.body())["result"] as Map<*, *>
    val bySpan = (result["resourceSpans"] as List<*>).map { it as Map<*, *> }
    val services = bySpan.mapNotNull { resource ->
        val attributes = (resource["resource"] as Map<*, *>)["attributes"] as List<*>
        attributes.map { it as Map<*, *> }.firstOrNull { it["key"] == "service.name" }
            ?.let { (it["value"] as Map<*, *>)["stringValue"] as String }
    }
    val spans = bySpan.flatMap { it["scopeSpans"] as List<*> }
        .flatMap { (it as Map<*, *>)["spans"] as List<*> }
        .map { (it as Map<*, *>)["name"] as String }
    return Trace(services.toSet(), spans.toSet())
}
