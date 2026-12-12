# ADR 0020: Metrics with Prometheus and Grafana

Status: Accepted

## Context

Tracing shows what happened to one payment. It doesn't answer how many payments went through in the last
hour, whether the outbox is getting longer because Kafka is down, or whether the ledger has started to
disagree with account-service. Those were only in the logs, one line at a time, or in `/health/reconciliation`
if someone thought to look.

## Decision

The OpenTelemetry agent the services already run with also sends metrics. It measures HTTP in and out, the
JVM, the database pool and Kafka by itself. On top of that the services count a few things of their own,
through a small `Metrics` helper in service-kit:

- `nordicbank.payments`, by outcome and error code
- `nordicbank.outbox.pending`, rows not sent to Kafka yet
- `nordicbank.ratelimit.refused`, by rule
- `nordicbank.ledger.dead_letters`
- `nordicbank.reconciliation.runs` and `nordicbank.reconciliation.mismatches`

Attributes only take values from a short, fixed list. Nothing from the request goes in, so a customer can't
make new series.

The agent pushes the metrics over OTLP to Prometheus every 15 seconds. Prometheus scrapes nothing. Everything
it serves, the OTLP endpoint and the query API, takes TLS with a client certificate from the local CA, and only
the three services, Grafana and e2e are on its list. It isn't published to the host.

Grafana reads Prometheus with its own client certificate. The data source, a NordicBank dashboard and four
alert rules come from `infra/grafana`, so nothing is clicked together by hand. It runs on
https://localhost:3001. The only way in is a Keycloak login through the `grafana` client, and only users with
its `viewer` or `admin` role get in, as that role in Grafana. There is no login form and no basic auth, so the
admin password from `.env` opens nothing. Grafana doesn't fetch plugins or send usage data.

e2e checks that Prometheus has the payments and the refused requests from the earlier checks, that it turns
away a client without a certificate, and that Grafana wants a login and has the dashboard.

## Alternatives

- Prometheus scraping each service on a `/metrics` port. The usual way, but every service would get one more
  port to protect, and the agent already speaks OTLP to Jaeger the same way.
- An OpenTelemetry Collector between the services and both backends. Would also be the place for sampling. One
  more container to run and configure, for no gain with two backends.
- Micrometer in Ktor. Would duplicate what the agent measures and needs wiring per library.
- Grafana Cloud or another hosted service. Data leaves the machine, and the project runs fully offline.

## Consequences

- Prometheus keeps two days on a volume. Gone with `docker compose down -v`.
- Anyone allowed to push can also query, and the other way round. Prometheus has one TLS setting for both.
- Alerts are mailed to `drift@nordicbank.local` over STARTTLS. Locally Mailpit catches them and shows them on
  https://localhost:8025, and e2e checks that the dead letter alert arrives. A counter that is new to
  Prometheus shows no increase, so the ledger sends its dead letter counter at 0 when it starts.
- Grafana is a confidential client with a secret, not a signed client assertion like the bank's own clients:
  Grafana can't make one. The secret is a local default in `.env`, put into the realm when it is imported.
- Health checks are in the HTTP metrics. The dashboard leaves them out of the request panels.
