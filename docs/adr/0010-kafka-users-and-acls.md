# ADR 0010: Kafka users and ACLs

Status: Accepted. The users log in with certificates instead of SCRAM since [ADR 0013](0013-client-certificates-and-postgres-tls.md).

## Context

Kafka had no login. Anything that could reach it on the Docker network, or on port 29092 from the host,
could read every topic and write to any of them. The ledger books whatever arrives on
`payments.payment-events.v1`, so writing a made-up payment event there was enough to move money in the
books. The checks in the ledger only stop events that don't balance or that it has seen before.

## Decision

Every client logs in as its own user, and Kafka only allows what an ACL names.

- The listeners the services and the host use (`kafka:9092` and `localhost:29092`) take SASL/SCRAM-SHA-512.
  SCRAM never sends the password, which matters while there is no TLS.
- The broker uses the `StandardAuthorizer`. Without an ACL nothing is allowed.
- Users: `account-service`, `ledger-service`, `dlt-replay`, `e2e` and `kafka-ui`, each with a password from
  `.env` and a development default in `compose.yaml`, the same as the database users.
- Only `account-service` and `dlt-replay` may write to the payment topic, plus `e2e`, which writes a copy and
  a broken event on purpose. Only `ledger-service` may write to the dead letter topic and use the
  `ledger-service` consumer group. `customer-portal` may read the payment topic, without a group, to tell
  customers when money comes in. Kafka UI can read and describe, nothing more.
- Users and ACLs are created by `infra/kafka/setup.sh` in `kafka-init`, with the topics. SCRAM users can only
  be added through a running broker, so the broker has a plaintext listener on `localhost:9091` for itself.
  `kafka-init` shares the Kafka container's network to reach it. That listener and the controller listener
  log in as `ANONYMOUS`, which is a super user, and can't be reached from outside the container.
- The clients get the login from `libs/kafka-kit`, so the services and the tools set it up the same way.
  Without a user it connects without SASL, which the Testcontainers tests use against a plain broker.

## Alternatives

- SASL/PLAIN. Simpler, because users can be listed in the broker's config, but the password goes over the
  wire as it is, and the wire has no TLS yet.
- mTLS with a certificate per service. The better choice once there is TLS, and it would cover encryption
  too. It needs a local CA and keystores for every client, which is a lot for a one-command setup.
- One shared user for all services. Stops outsiders but not a service that writes where it shouldn't.

## Consequences

- A change to the users or ACLs is a change to `setup.sh`. It runs on every start, so new ACLs come in with
  the next `docker compose up`. A removed ACL stays until `docker compose down -v`.
- Running a service or tool from the host needs `KAFKA_USERNAME` and `KAFKA_PASSWORD`.
- The e2e user can write to the payment topic. It's a test tool, but it means that password is as sensitive
  as account-service's.
- The traffic is still not encrypted. [ADR 0012](0012-tls-to-kafka-and-redis.md) adds TLS.
