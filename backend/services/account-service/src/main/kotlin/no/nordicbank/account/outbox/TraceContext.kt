package no.nordicbank.account.outbox

import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.context.Context

/**
 * Keeps a payment's trace going across the outbox. The request that makes the payment and the job that sends
 * the event later run in different threads, at different times, so the trace is saved with the outbox row as
 * a W3C traceparent and picked up again when the row is sent.
 *
 * Without the OpenTelemetry agent nothing is traced: [current] gives null and [continued] just runs the block.
 */
object TraceContext {
    private val tracer get() = GlobalOpenTelemetry.getTracer("no.nordicbank.account.outbox")

    /** The trace this thread is in, or null if there is none. */
    fun current(): String? {
        val span = Span.current().spanContext
        return if (span.isValid) "00-${span.traceId}-${span.spanId}-${span.traceFlags.asHex()}" else null
    }

    /** Runs [block] in a new span [name], under [traceparent] if there is one. */
    fun <T> continued(traceparent: String?, name: String, block: () -> T): T {
        val span = tracer.spanBuilder(name).setParent(parent(traceparent)).startSpan()
        val result = runCatching { span.makeCurrent().use { block() } }
        result.exceptionOrNull()?.let {
            span.recordException(it)
            span.setStatus(StatusCode.ERROR)
        }
        span.end()
        return result.getOrThrow()
    }

    // version-traceid-spanid-flags, as current() writes it. Anything else starts a new trace.
    private fun parent(traceparent: String?): Context {
        val parts = traceparent?.split("-")
        if (parts == null || parts.size != PARTS) return Context.root()
        val remote = SpanContext.createFromRemoteParent(
            parts[1],
            parts[2],
            TraceFlags.fromHex(parts[3], 0),
            TraceState.getDefault(),
        )
        return if (remote.isValid) Context.root().with(Span.wrap(remote)) else Context.root()
    }

    private const val PARTS = 4
}
