package no.nordicbank.account.outbox

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor

class TraceContextTest :
    FunSpec({
        test("without tracing there is no traceparent, and the block still runs") {
            GlobalOpenTelemetry.resetForTest()
            TraceContext.current() shouldBe null
            TraceContext.continued(null, "outbox send") { 42 } shouldBe 42
        }

        test("the span that sends the event is a child of the request's span, from the saved traceparent") {
            GlobalOpenTelemetry.resetForTest()
            val spans = InMemorySpanExporter.create()
            val tracing = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build()
            val sdk = OpenTelemetrySdk.builder().setTracerProvider(tracing).buildAndRegisterGlobal()
            try {
                val request = sdk.getTracer("test").spanBuilder("POST /payments").startSpan()
                val saved = request.makeCurrent().use { TraceContext.current() }
                request.end()
                saved shouldNotBe null

                // Later, in another thread with no trace of its own.
                TraceContext.continued(saved, "outbox send") { TraceContext.current() }

                val send = spans.finishedSpanItems.single { it.name == "outbox send" }
                send.traceId shouldBe request.spanContext.traceId
                send.parentSpanId shouldBe request.spanContext.spanId
            } finally {
                sdk.close()
                GlobalOpenTelemetry.resetForTest()
            }
        }
    })
