# ADR 0019: Tracing with OpenTelemetry and Jaeger

Status: Accepted

## Context

A payment touches the portal, account-service, Postgres, Redis, Kafka and the ledger. When one was slow or
failed, the only way to follow it was to read four containers' logs side by side and match times. The
request id only lived inside one service, and nothing tied the ledger's booking to the request that made the
payment, since the event goes through the outbox some time later in another thread.

## Decision

The three services run with the OpenTelemetry Java agent. It traces incoming and outgoing HTTP, JDBC, Redis
and Kafka without changes to the code, and passes the trace on in the `traceparent` header and in Kafka
record headers. The agent jar is a Gradle dependency put into each service's distribution, so it is checked
against `verification-metadata.xml` like every other jar.

The outbox breaks the trace, so the request's `traceparent` is saved in the outbox row. The job that sends
the row starts an `outbox send` span under it, and the agent's Kafka instrumentation carries it on to the
ledger. A payment is one trace from the click in the portal to the ledger's booking.

Traces go to Jaeger, which keeps them in memory. OTLP only takes TLS with a client certificate from the
local CA, the same as Kafka and Redis, so nothing else on the network can send made-up spans. The UI is on
https://localhost:16686.

Every log line has the trace id next to the request id, so a line in the log can be looked up in Jaeger.

e2e sends a payment with its own `traceparent` and checks that Jaeger has spans from account-service, the
outbox and the ledger in that trace.

## Alternatives

- Instrumenting by hand with the OpenTelemetry API, or Ktor's OpenTelemetry plugin. More control, but every
  client (JDBC, Lettuce, Kafka, the JDK's HttpClient) would need wiring, and the agent does it already.
- An OpenTelemetry Collector in front of Jaeger. That is where sampling, filtering and sending to more than
  one backend would go. Not needed for one backend.
- Zipkin or Grafana Tempo. Both would do. Jaeger v2 is built on the Collector and runs as one container.
- Downloading the agent in the Dockerfile. Simpler, but then it is the one jar no hash is checked for.

## Consequences

- Metrics and logs are not sent anywhere yet. The agent can export them, but Jaeger only takes traces.
  Prometheus and Grafana, or Loki, would be the next step.
- Everything is sampled except health checks and database calls no request started, which
  `infra/otel/agent.yaml` drops. Fine locally; a real setup would sample.
- Spans hold URLs, SQL with the values taken out, and Kafka topics. URLs have account numbers in them, so
  Jaeger has to be treated like the logs: only for people who may read those.
- Jaeger keeps traces in memory, so they are gone after a restart.
- The UI has no login. It only listens on 127.0.0.1, like Kafka UI.
