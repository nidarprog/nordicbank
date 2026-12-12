# ADR 0013: Client certificates for Kafka and Redis, TLS for Postgres

Status: Accepted

## Context

After ADR 0012 Kafka and Redis only took TLS, but the services still logged in with passwords, one per
service in `.env`. A password can be copied out of an environment variable, a log or a shell history and used
from anywhere that reaches the port. Postgres had no TLS at all: the login used SCRAM, so the passwords stayed
off the wire, but every query and every answer, balances and payments included, went over the Docker network
in plain text.

## Decision

Kafka and Redis log the services in by their client certificate, and Postgres only takes TLS.

- `infra/certs/make-certs.sh` also makes one client certificate per service and tool: account-service,
  ledger-service, customer-portal, dlt-replay, e2e and kafka-ui. The name in the certificate is the user
  Kafka's and Redis's ACLs already knew, so the ACLs didn't change.
- Every container gets a volume with only its own key. The services all run as uid 999, so one shared volume
  with file permissions would let any of them read the others' keys, and Redis's and Postgres's.
- Kafka's `INTERNAL` and `EXTERNAL` listeners are `SSL` with `ssl.client.auth=required`. A mapping rule turns
  `CN=account-service` into `User:account-service`. The SCRAM users are gone.
- Redis has `tls-auth-clients yes` and `tls-auth-clients-user CN`, so a client is logged in as the user named
  in its certificate. The users have no password, so `AUTH` can't log in as them, and a certificate with a
  name Redis has no user for ends up as the default user, which is off.
- Postgres has `ssl=on` and its own `pg_hba.conf`: plain connections from outside the container are turned
  away, TLS ones log in with SCRAM as before. The services and Keycloak use `sslmode=verify-full` with the CA.
- e2e checks that Kafka and Redis refuse a client without a certificate or without TLS, and that Postgres
  refuses a login without TLS.

## Alternatives

- Keep the passwords next to the certificates. Two things to steal instead of one, but also two things to
  set up and rotate, and the certificate alone already says who the client is.
- Client certificates for Postgres too. Possible with `clientcert=verify-full`, but then the database users
  would have to match the certificate names, and the database passwords would only be a second check. Left
  for later.
- Certificates from a secrets manager or cert-manager. The right thing on Kubernetes, too much for a
  one-command local setup.

## Consequences

- `.env.example` has no Kafka or Redis passwords any more. The database passwords are still there.
- Adding a service that uses Kafka or Redis means adding it to `CLIENTS` in `make-certs.sh`, a volume in
  `compose.yaml` and ACLs. A missing certificate makes `certs-init` start over with a new CA, so every key
  changes at once.
- Running a tool from the host needs its key out of its volume, for example
  `docker run --rm -v nordicbank_certs-dlt-replay:/certs:ro --entrypoint cat apache/kafka:4.3.2 /certs/client.pem`.
- A stolen key works until the certificates are made again with `docker compose down -v`. There is no
  revocation list; the certificates last 825 days.
- The Testcontainers tests for Redis make their certificates with the same script, so the ACLs and the login
  by certificate are tested outside e2e too. The Kafka tests still use a plain broker.
