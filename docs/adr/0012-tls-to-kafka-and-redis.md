# ADR 0012: TLS to Kafka and Redis

Status: Accepted

## Context

Kafka and Redis had a login per service (ADR 0010 and 0011), but the traffic was plain. Anyone who could
listen on the Docker network could read every payment event and every portal session, and Redis's `AUTH`
sent the passwords as they are. SCRAM kept Kafka's passwords off the wire, but not the events.

## Decision

Kafka and Redis only take TLS from the services, and the clients only trust a CA made for this setup.

- `certs-init` runs `infra/certs/make-certs.sh` once and makes a CA, a certificate for Kafka and one for
  Redis. Both have `kafka`/`redis` and `localhost` as names, since the host reaches them on their published
  ports.
- Each container only gets the volume it needs: `certs-ca` with the CA's certificate for the clients,
  `certs-kafka` with Kafka's key and `certs-redis` with Redis's. File permissions alone aren't enough here,
  since the services run as the same uid as Redis.
- The CA's key is deleted as soon as it has signed the two certificates, so nothing else can be signed with
  it.
- Kafka's `INTERNAL` and `EXTERNAL` listeners are `SASL_SSL`, with the key and certificate as one PEM file.
  The plaintext listeners on `localhost:9091` and `:9093` inside the Kafka container are as before.
- Redis has `port 0` and only a TLS port. `infra/redis/start.sh` turns it on when `TLS_DIR` is set.
- The services, the tools and Kafka UI get `ca.crt` and nothing else. `KafkaConnection` and
  `RedisConnection` take the CA file, trust only that, and check the host name in the certificate.
- e2e checks that Kafka refuses a client without TLS even with the right password, and that Redis hangs up
  on a connection without TLS.

## Alternatives

- mTLS, with a client certificate per service instead of passwords. Stronger, since there is no password
  to steal, but every service then needs its own key and certificate. That fits better with a secrets
  manager on Kubernetes than with Docker Compose.
- Certificates checked into the repository. Easier to start, but then everyone who clones it has the same
  CA key, and anyone could make certificates the services would trust.
- The JVM's default truststore with the CA added. Then the services would also trust every public CA for
  Kafka and Redis, which they have no reason to.

## Consequences

- `docker compose down -v` makes a new CA on the next start. Nothing outside the stack trusts the old one,
  so nothing needs to change.
- Running a service or tool from the host needs the CA: `docker compose cp account-service:/certs/ca.crt ca.crt`, then
  `KAFKA_CA_FILE` or `REDIS_CA_FILE` pointing at it.
- The certificates last 825 days. After that `down -v` makes new ones.
- The Testcontainers tests still use Kafka and Redis without TLS. The TLS setup is tested in e2e.
- Postgres and the HTTP between the services are still plain. [ADR 0013](0013-client-certificates-and-postgres-tls.md)
  adds TLS to Postgres.
