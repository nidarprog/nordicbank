package no.nordicbank.service

import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.api.common.Attributes

/**
 * Our own counters and gauges, next to what the OpenTelemetry agent measures by itself (HTTP, JVM, Kafka,
 * the database pool). The agent sends them to Prometheus. Without the agent, as in the tests, they do nothing.
 *
 * Attribute values must come from a short, fixed list (an outcome, an error code), never from the request,
 * or every new value becomes a new series in Prometheus.
 */
object Metrics {
    private const val SCOPE = "no.nordicbank"

    fun count(name: String, description: String, vararg attributes: Pair<String, String>) =
        add(name, description, 1, attributes)

    /**
     * Sends the counter at 0 before anything has happened. Prometheus's increase() can't see the first step of a
     * counter it has never seen, so an alert on the first event after a restart would never fire.
     */
    fun start(name: String, description: String, vararg attributes: Pair<String, String>) =
        add(name, description, 0, attributes)

    private fun add(name: String, description: String, amount: Long, attributes: Array<out Pair<String, String>>) {
        val values = Attributes.builder().apply { attributes.forEach { (key, value) -> put(key, value) } }.build()
        GlobalOpenTelemetry.getMeter(SCOPE).counterBuilder(name).setDescription(description).build()
            .add(amount, values)
    }

    /** [read] is called on each export. Null leaves the gauge out of that export. */
    fun gauge(name: String, description: String, read: () -> Long?): AutoCloseable =
        GlobalOpenTelemetry.getMeter(SCOPE).gaugeBuilder(name).setDescription(description).ofLongs()
            .buildWithCallback { measurement -> read()?.let { measurement.record(it) } }
}
