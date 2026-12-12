@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import com.nimbusds.jose.util.JSONArrayUtils
import com.nimbusds.jose.util.JSONObjectUtils
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.StringDeserializer
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID

internal const val KARI_CHECKING = "NO0300000000011"
internal const val OLA_CHECKING = "NO0300000000033"
internal const val KARI_SAVINGS = "NO0300000000022"

// Returns the PaymentCompleted record from Kafka, so the ledger checks can send it again. freshKari logs kari in
// again, for the payment above the limit, which needs a login newer than STEP_UP_MAX_AGE_SECONDS.
fun paymentChecks(kari: Customer, ola: Customer, freshKari: () -> Customer): ConsumerRecord<String, String>? {
    val karisBefore = balance(kari, KARI_CHECKING)
    val olasBefore = balance(ola, OLA_CHECKING)
    val key = UUID.randomUUID().toString()
    val body = payment(KARI_CHECKING, OLA_CHECKING, "250.00")

    val first = pay(kari, key, body)
    val paymentId = runCatching { JSONObjectUtils.parse(first.body())["id"] as String }.getOrNull()
    check("kari pays 250.00 to ola") { first.statusCode() == 201 && paymentId != null }

    check("retry with the same Idempotency-Key gives the same payment back") {
        val retry = pay(kari, key, body)
        retry.statusCode() == 201 &&
            retry.headers().firstValue("Idempotent-Replayed").orElse("") == "true" &&
            JSONObjectUtils.parse(retry.body())["id"] == paymentId
    }
    check("money moved exactly once") {
        balance(kari, KARI_CHECKING) == karisBefore - BigDecimal("250.00") &&
            balance(ola, OLA_CHECKING) == olasBefore + BigDecimal("250.00")
    }
    historyChecks(kari, ola, paymentId)
    check("same Idempotency-Key with another amount is refused") {
        val response = pay(kari, key, payment(KARI_CHECKING, OLA_CHECKING, "1.00"))
        response.statusCode() == 422 && response.body().contains("idempotency_key_reused")
    }
    check("kari can't pay from ola's account") {
        val response = pay(kari, UUID.randomUUID().toString(), payment(OLA_CHECKING, KARI_CHECKING, "1.00"))
        response.statusCode() == 404 && response.body().contains("account_not_found")
    }
    check("paying more than the balance is refused") {
        val tooMuch = payment(KARI_CHECKING, OLA_CHECKING, "999999999.00")
        val response = pay(freshKari(), UUID.randomUUID().toString(), tooMuch)
        response.statusCode() == 422 && response.body().contains("insufficient_funds")
    }
    check("token without the payments scope can't pay") {
        val response = pay(ola, UUID.randomUUID().toString(), payment(OLA_CHECKING, KARI_CHECKING, "1.00"))
        response.statusCode() == 403 && response.body().contains("insufficient_scope")
    }
    val event = paymentId?.let { findEvent(it) }
    check("payment event reaches Kafka through the outbox") { event != null }
    return event
}

private fun historyChecks(kari: Customer, ola: Customer, paymentId: String?) {
    check("the payment is the newest in both histories, out for kari and in for ola") {
        val karis = history(kari, KARI_CHECKING).newest() ?: return@check false
        val olas = history(ola, OLA_CHECKING).newest() ?: return@check false
        karis["id"] == paymentId &&
            karis["direction"] == "OUT" &&
            karis["counterpartIban"] == OLA_CHECKING &&
            olas["id"] == paymentId &&
            olas["direction"] == "IN" &&
            olas["counterpartIban"] == KARI_CHECKING
    }
    check("ola can't read the history of kari's account") {
        val response = history(ola, KARI_CHECKING)
        response.statusCode() == 404 && response.body().contains("account_not_found")
    }
}

private fun history(customer: Customer, iban: String): HttpResponse<String> {
    val path = "/accounts/$iban/payments"
    val proof = customer.key.proof("GET", "$accountsPublic$path", customer.token)
    return get("$accounts$path", "DPoP ${customer.token}", proof)
}

private fun HttpResponse<String>.newest(): Map<*, *>? =
    (JSONObjectUtils.parse(body())["payments"] as List<*>).firstOrNull() as Map<*, *>?

internal fun payment(from: String, to: String, amount: String) =
    """{"fromIban":"$from","toIban":"$to","amount":"$amount","currency":"NOK","message":"e2e"}"""

internal fun pay(
    customer: Customer,
    idempotencyKey: String,
    body: String,
    traceparent: String? = null,
): HttpResponse<String> {
    val proof = customer.key.proof("POST", "$accountsPublic/payments", customer.token)
    val request = HttpRequest.newBuilder(URI("$accounts/payments"))
        .header("Authorization", "DPoP ${customer.token}")
        .header("DPoP", proof)
        .header("Idempotency-Key", idempotencyKey)
        .header("Content-Type", "application/json")
        .apply { if (traceparent != null) header("traceparent", traceparent) }
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build()
    return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
}

internal fun balance(customer: Customer, iban: String): BigDecimal {
    val proof = customer.key.proof("GET", "$accountsPublic/accounts", customer.token)
    val response = get("$accounts/accounts", "DPoP ${customer.token}", proof)
    val account = JSONArrayUtils.parse(response.body()).map { it as Map<*, *> }.first { it["iban"] == iban }
    return BigDecimal((account["balance"] as Map<*, *>)["amount"] as String)
}

// Reads the topic from the start and looks for the payment. Gives the outbox publisher up to 15 seconds.
private fun findEvent(paymentId: String): ConsumerRecord<String, String>? {
    val consumer = KafkaConsumer(
        kafkaConnection.config() + mapOf<String, Any>(
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
        ),
        StringDeserializer(),
        StringDeserializer(),
    )
    return consumer.use {
        val partitions = it.partitionsFor("payments.payment-events.v1")
            .map { info -> TopicPartition(info.topic(), info.partition()) }
        it.assign(partitions)
        it.seekToBeginning(partitions)
        val deadline = Instant.now().plusSeconds(15)
        var found: ConsumerRecord<String, String>? = null
        while (found == null && Instant.now().isBefore(deadline)) {
            found = it.poll(Duration.ofMillis(500)).firstOrNull { record ->
                record.key() == paymentId &&
                    String(record.headers().lastHeader("event-type")?.value() ?: ByteArray(0)) == "PaymentCompleted"
            }
        }
        found
    }
}
