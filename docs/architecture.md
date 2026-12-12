# Architecture

## Goals

1. **Security first.** Financial-grade API security (FAPI 2.0) is part of the foundation, not added at the end.
2. **Correct money handling.** Integer minor units, double-entry bookkeeping, idempotent operations.
3. **One-command startup.** `docker compose up --build -d --wait` runs the whole platform; CI proves it on every push.
4. **Deep before wide.** A few services done properly beat many half-finished ones.

## Current system

```mermaid
flowchart LR
    browser([Browser]) -->|session cookie| web[web<br/>nginx + React page]
    web -->|/api, /login, /callback| portal[customer-portal<br/>Ktor BFF]
    portal -->|PAR, PKCE, private_key_jwt, DPoP| kc
    portal -->|DPoP-bound token + proof| acc
    portal -->|DPoP-bound token + proof| led
    portal -->|sessions| redis
    kafka -->|payment events| portal
    fintech([Fintech client<br/>backend/tools/e2e]) -->|PAR, PKCE, private_key_jwt, DPoP| kc[Keycloak<br/>realm nordicbank]
    fintech -->|DPoP-bound token + proof| acc[account-service<br/>Ktor]
    acc -->|jti replay check| redis
    acc -->|JWKS, internal network| kc
    acc -->|jOOQ / JDBC| pg[(PostgreSQL<br/>db: accounts)]
    acc -->|outbox publisher| kafka[(Kafka KRaft)]
    kafka -->|payment events| led[ledger-service<br/>Ktor]
    fintech -->|DPoP-bound token + proof| led
    led -->|jti replay check| redis
    led -->|jOOQ / JDBC| pgl[(PostgreSQL<br/>db: ledger)]
    kc --> pgk[(PostgreSQL<br/>db: keycloak)]
    init[kafka-init] -->|topics, users, ACLs| kafka
    ui[Kafka UI] --> kafka
    redis[(Redis)]
    certs[certs-init] -->|certificates| kafka
    certs -->|certificates| redis
```

account-service publishes payment events to Kafka, and ledger-service books them. Both services share
`libs/ktor-security` for tokens and `libs/service-kit` for database, health and HTTP setup.

Every Kafka client logs in as its own user with a client certificate, set up through `libs/kafka-kit`. The
name in the certificate is the user. Kafka only allows
what an ACL names: account-service writes payment events, the ledger reads them and writes the dead letter
topic, dlt-replay reads that and writes back, and Kafka UI only reads. The ACLs are in
`backend/infra/kafka/setup.sh`.

Redis also has one user per service, made by `backend/infra/redis/start.sh`, and logs a client in as the user named
in its certificate. account-service and the ledger can only add DPoP replay keys, the portal can only touch
its own sessions, and a client without a certificate doesn't get in. See [ADR 0011](adr/0011-redis-users-and-acls.md).

Kafka, Redis and Postgres only take TLS from the services. `certs-init` makes a local CA, a certificate for
each server and one per client the first time the stack starts, and deletes the CA's key afterwards. Every
container gets a volume with only its own key and the CA, and the clients check the server's host name.
Postgres still logs the services in with their database passwords, but only over TLS. Everything over HTTP
is HTTPS too, from the browser to the portal and Keycloak and between the services, and Keycloak runs in
production mode. See [ADR 0014](adr/0014-https-and-keycloak-production-mode.md),
[ADR 0012](adr/0012-tls-to-kafka-and-redis.md) and [ADR 0013](adr/0013-client-certificates-and-postgres-tls.md).

### Fintech login

The `fintech-simulator` client has the `fapi` role, so Keycloak applies the `fapi-2-dpop-security-profile`
to it. A login goes like this:

1. The client posts the authorization request to the PAR endpoint, authenticated with a JWT signed by its
   own key (private_key_jwt), and gets a `request_uri` back. Only that goes through the browser.
2. The customer logs in and approves access on the consent page.
3. Keycloak redirects with `code`, `state` and `iss`. The client checks `state` and `iss`.
4. The client swaps the code for a token, sending the PKCE verifier, a new client assertion and a DPoP proof.
   The token is bound to the DPoP key and only carries the `customer` role (full scope is off).

The client's private key is never stored. The e2e run generates one at start and serves the public half on
`https://e2e:8443/.well-known/jwks.json`, the `jwks.url` on the client in the realm file, with the e2e
container's own certificate. Keycloak fetches it from there when it checks a client assertion, the same way
it gets the ledger's key, so the e2e run doesn't need the admin account. Keycloak only finds the container by that name when it runs with `--use-aliases`.

The redirect URI is `https://localhost:3002/callback` because the profile refuses plain http.
Nothing listens there; the client reads the code from the redirect itself.

Access tokens for this client are signed with ES256. The profile would otherwise pick PS256, which the JWT
library in the services doesn't support.

### Payments

`POST /payments` moves money between two accounts in the bank. It needs the `customer` role and the
`payments` scope, which the customer grants on the consent page. A token for a client that only got
`openid` can read accounts but not pay.

- Amounts are decimal strings (`"250.00"`) in the API and whole øre (`BIGINT`) in the database.
- `Idempotency-Key` is required. Same key and same body returns the first result with
  `Idempotent-Replayed: true`. Same key with a different body is refused with 422.
- Both balances, the payment row and the outbox event are written in one transaction. The account rows are
  locked in id order, and a check constraint stops a balance from going below zero.
- Paying from an account the customer doesn't own answers 404, the same as an account that doesn't exist.
- Payments above 10 000 kr need a login from the last 5 minutes. account-service reads `auth_time` in the
  token and otherwise answers 401 with `insufficient_user_authentication` and `max_age` in
  `WWW-Authenticate` (RFC 9470). Both limits are set with `STEP_UP_THRESHOLD_MINOR` and
  `STEP_UP_MAX_AGE_SECONDS`.
- The customer can set a lower limit of their own with `PUT /payment-limit`. Lowering it is always
  allowed. Raising it needs the same recent login, and it can't go above the bank's limit.
- `GET /accounts/{iban}/payments` lists payments to and from one of the customer's accounts, newest first,
  20 at a time. The answer has a `next` cursor (time and id of the last line) to get the ones before. A
  cursor instead of a page number, so a payment coming in while the customer reads doesn't move lines from
  one page to the next. Reading only needs the `customer` role. Someone else's account answers 404.
- `/payees` keeps the account numbers a customer has saved, with a name, at most 50 each and each number
  once. Reading needs the `customer` role, saving and removing the `payments` scope too. Someone else's
  payee answers 404. A saved payee is only for picking in the portal: paying to it is checked like any
  other payment.

See [ADR 0004](adr/0004-payments-and-outbox.md) for why this lives in account-service and uses an outbox.

### Audit log

account-service writes who did what to `audit_event`: payments made and refused, payments and limit changes
that needed a new login first, limit changes, payees saved and removed, and the ledger reading every balance. Each row has the `sub`,
the client (`azp`) and the request id. Rows that come with a change are written in the same transaction.

Each row's hash covers its fields and the hash before it, so a changed or missing row breaks the chain from
there on. The table refuses updates and deletes, `/health/audit` says whether the chain holds, and every row is
also copied to the Kafka topic `audit.audit-events.v1` through the outbox. e2e checks every hash in that copy.
The customer sees their own rows on `/activity`, only through the portal.

See [ADR 0017](adr/0017-audit-log.md).

### Customer support and supervision

Staff use the support app on https://localhost:3003: `frontend/support`, served by nginx in `support-web`, in
front of `support-portal`, which is the portal backend run with `PORTAL_STAFF=true` and its own Keycloak client.
Staff log in with a password and a one-time code, and account-service only takes staff tokens with `acr` `mfa`
from that client.

Support asks for access to a customer with the customer's account number, a case number and a reason. The
customer sees the request in the portal and says yes or no. After a yes, support can read the customer's
accounts and payments for 30 minutes, with account numbers cut down and no messages. Every step and every read
is in the audit log, and the customer sees it under "Aktivitet". Supervision (`auditor`) reads the whole audit
log and checks the chain, and can't ask for access.

See [ADR 0021](adr/0021-support-access-with-customer-consent.md).

### Encrypted fields

Account names and saved payees' names and account numbers are encrypted with OpenBao's transit engine before
they go into Postgres, with a key per customer that never leaves OpenBao. See
[ADR 0022](adr/0022-field-encryption-with-openbao-transit.md).

### Ledger

ledger-service reads `PaymentCompleted` from the `payments.payment-events.v1` topic and books each payment as a journal
entry with two postings, minus on the debit account and plus on the credit account.

- Postgres refuses an entry that doesn't sum to zero (deferred constraint trigger, checked at commit).
- Entries and postings can't be updated or deleted. Triggers block it.
- `event_id` is unique, so an event delivered twice is booked once.
- Offsets are committed after the database commit. If booking fails the consumer seeks back and tries again.
- An event that can't be booked goes to `payments.payment-events.v1.dlt` with headers saying where it came
  from and why. That is a broken event, or one the database refuses for good (SQLState 22, 23 or P0) a few
  times in a row. Other database errors are retried until they pass, so a Postgres restart doesn't empty
  the queue into the dead letter topic.
- `backend/tools/dlt-replay` lists the dead letter topic and sends one event at a time back to
  `payments.payment-events.v1` once the problem is fixed (`docker compose run --rm dlt-replay list`, then
  `replay <partition>:<offset>`).
- `GET /ledger/accounts` returns the caller's balances, summed from the postings.
- A job compares every account with account-service every 5 minutes (30 seconds in Compose). It logs in
  as the Keycloak client `ledger-service` with client credentials, a signed client assertion and a
  DPoP-bound token, and reads `GET /internal/balances`, which only the `reconciler` role may call. The
  same difference two runs in a row is a mismatch: logged as an error and saved in the ledger's database.
  `GET /health/reconciliation` shows the last run without naming accounts.

The e2e run makes a payment, waits for the consumer to catch up, and checks that the ledger and
account-service agree for both test users. Then it sends the same event again and checks nothing changed.

See [ADR 0005](adr/0005-ledger-service.md).

### Customer portal

The portal is two parts. `frontend/web` is the React page, served by nginx in the `web` container on
https://localhost:3000. `backend/services/customer-portal` is a small Ktor backend for it (a BFF), with no
page of its own and no published port. nginx passes `/api`, `/login`, `/callback` and `/logout` on to it, so
the browser sees one origin and the session cookie stays first party. The browser never sees a token.

Another frontend doesn't go through this backend. A mobile app or a partner gets its own OAuth client in
Keycloak and uses the API of account-service and ledger-service directly, as the fintech client does.

1. `/login` pushes the authorization request to Keycloak (PAR) with PKCE and a client assertion, keeps
   `state`, `nonce` and the PKCE verifier in Redis, and sends the browser to Keycloak with only a
   `request_uri`.
2. `/callback` checks `state` and `iss`, swaps the code for a DPoP-bound token and verifies the ID token
   (ES256, issuer, audience, nonce). The login state can only be used once.
3. The token from the code exchange has both services in `aud`, so it isn't used. The portal refreshes
   twice, with `scope` narrowed to one service each time, and keeps one token per service.
   See [ADR 0015](adr/0015-one-token-per-service.md).
4. The tokens go into Redis under a hash of a new session id. The browser gets the id in an HttpOnly,
   Secure, SameSite=Lax cookie.
5. `/api/accounts` calls account-service and ledger-service, each with its own token and a DPoP proof, and
   shows both balances side by side. Tokens close to expiry are refreshed.
6. `/api/payments` passes a payment on to account-service. The page makes the `Idempotency-Key` once per
   payment and sends the same key if it has to try again, so a timeout can't lead to paying twice. The
   portal only reads the known fields of the body and builds the request to account-service itself.
7. When account-service asks for a newer login, the portal passes the 401 on instead of ending the
   session. The page keeps the payment in sessionStorage and sends the customer to `/login?step_up=1`.
   That login asks Keycloak for `max_age=0` and `prompt=login`, so the password is needed even with a
   Keycloak session, and the callback checks `auth_time` in the ID token. The old session is replaced.
   Raising the payment limit from the page works the same way.
8. `/api/accounts/{iban}/payments` passes the history on. The account number and cursor are checked
   before they go into account-service's URL, so the page can't change the path or add parameters.
   The page can open one payment as a receipt to print. It only uses what the history already gave it.
9. `/api/activity` passes the customer's own audit entries on. account-service only gives them to the
   portal, not to the fintech client.
10. `/logout` ends the session in the portal and in Keycloak.
11. `/api/payees` passes the saved payees on. The id in `DELETE /api/payees/{id}` must look like a UUID
    before it goes into account-service's URL.
12. `/api/apps` lists the apps outside the bank the customer has let in on Keycloak's consent screen, and
    `DELETE /api/apps/{clientId}` takes that back. Keycloak keeps the consents, and the portal reads them
    through Keycloak's account API with a fourth token from the same login: scope `consents`, audience
    `account`, and only the account roles `view-applications` and `manage-consent`, so it can't change the
    customer's profile or anything else. After a consent is withdrawn Keycloak refuses the app's refresh
    token. An access token it already has works until it runs out, five minutes at most.
13. `/api/events` is a stream of server-sent events with the money that comes in to the customer's
    accounts while the page is open. The portal reads the payment topic from the end, without a consumer
    group, so every instance sees every event, and only passes on those where the customer is the receiver
    and the payer is someone else. Nothing is stored: what came in while the page was closed is in the
    history. The page reads the stream with fetch so the `X-CSRF` header goes along, shows a notice and
    reads the balances again. The stream ends after five minutes and the page opens a new one, so a session
    that has ended can't keep one open for long.

A transfer between your own accounts is a normal payment from the page's side, with the same limit and
the same step-up. The page just lets you pick both accounts.

The portal is the bank's own app, so its tokens get the `payments` scope without a consent screen. The
fintech client still has to ask the customer.

The portal's signing key and DPoP key only exist in memory. Keycloak reads the public key from
`/.well-known/jwks.json`, so there is no client secret. `/api` calls and logout need an `X-CSRF` header,
and pages get a strict Content Security Policy.

See [ADR 0006](adr/0006-customer-portal-bff.md).

### Token validation

`libs/ktor-security` is shared by every Ktor service and enforces:

- Signature check with the key matching the token's `kid`, fetched from Keycloak's JWKS (cached, rate limited).
  The algorithm comes from the key, not the token header, which blocks algorithm confusion attacks.
- Exact `iss`, required `aud` (the service's own name), `exp` with 5 seconds of leeway, and a UUID `sub`.
- Role checks per route, answered with 403, separate from authentication failures (401).
- DPoP (RFC 9449): only `Authorization: DPoP` is accepted. The proof must be signed with the key in the
  token's `cnf.jkt`, match the method and URL, carry the hash of the token in `ath`, be at most 60 seconds
  old, and use a `jti` that Redis hasn't seen before.
- Rate limits per customer: each service counts the requests of every `sub` in Redis, reads and writes apart,
  and answers 429 with `Retry-After` over the limit. See [ADR 0018](adr/0018-rate-limiting.md).

Tokens carry the public issuer `https://localhost:8443/realms/nordicbank`, while services fetch keys over the
internal Docker network at `https://keycloak:8443`. The issuer check and the network path are therefore independent.

### Tracing

The services run with the OpenTelemetry agent and send traces to Jaeger over mTLS. The request's trace is
saved with the outbox row, so the event sent later, and the ledger's booking of it, are in the same trace as
the payment. Log lines carry the trace id. What the agent sends is set in `backend/infra/otel/agent.yaml`, which also
drops health checks and database calls no request started, so they don't bury the rest. See
[ADR 0019](adr/0019-tracing-with-opentelemetry.md).

### Metrics

The same agent sends metrics to Prometheus over mTLS every 15 seconds: HTTP, JVM, the database pool and
Kafka, plus the services' own counters for payments, the outbox, the rate limit, dead letters and the
reconciliation. Grafana reads them with its own client certificate and has a NordicBank dashboard and alert
rules for a growing outbox, mismatches, dead letters and 5xx. Alerts are mailed to operations; locally
Mailpit catches the mail. See
[ADR 0020](adr/0020-metrics-with-prometheus-and-grafana.md).

### Data ownership

Each service owns its database and database user. `account.owner_id` is the customer's Keycloak `sub`, and the
services only ever query by the subject in the validated token, never by an id taken from the request.

## Target architecture

```mermaid
flowchart LR
    portal[customer-portal<br/>React + BFF] --> kc[Keycloak]
    fintech[Fintech simulator] -->|FAPI 2.0: PAR + PKCE + DPoP| kc
    fintech --> gw[API gateway]
    portal --> acc[account-service<br/>accounts and payments]
    gw --> acc
    gw --> consent[consent-service]
    acc -->|outbox| kafka[(Kafka)]
    kafka --> ledger[ledger-service<br/>double-entry]
    acc & ledger & consent --> pg[(PostgreSQL)]
    gw --> redis[(Redis<br/>DPoP jti replay cache)]
```

## Decisions

Recorded as ADRs in [docs/adr](adr):

- [0001 Ktor instead of Spring Boot](adr/0001-ktor-instead-of-spring-boot.md)
- [0002 Docker Compose as the primary way to run the platform](adr/0002-docker-compose-first.md)
- [0003 Keycloak for FAPI 2.0, DPoP and PAR](adr/0003-keycloak-fapi2.md)
- [0004 Payments in account-service, events through an outbox](adr/0004-payments-and-outbox.md)
- [0005 A separate ledger with double-entry bookkeeping](adr/0005-ledger-service.md)
- [0006 Customer portal with a backend for frontend](adr/0006-customer-portal-bff.md)
- [0007 A new login for large payments](adr/0007-step-up-for-large-payments.md)
- [0008 Dead letter topic for the ledger](adr/0008-dead-letter-topic-for-the-ledger.md)
- [0009 A reconciliation job in the ledger](adr/0009-reconciliation-job.md)
- [0010 Kafka users and ACLs](adr/0010-kafka-users-and-acls.md)
- [0011 Redis users and ACLs](adr/0011-redis-users-and-acls.md)
- [0012 TLS to Kafka and Redis](adr/0012-tls-to-kafka-and-redis.md)
- [0013 Client certificates for Kafka and Redis, TLS for Postgres](adr/0013-client-certificates-and-postgres-tls.md)
- [0014 HTTPS everywhere and Keycloak in production mode](adr/0014-https-and-keycloak-production-mode.md)
- [0015 One access token per service](adr/0015-one-token-per-service.md)
- [0016 Pin every dependency to what was tested](adr/0016-pinned-dependencies.md)
- [0017 Audit log with a hash chain](adr/0017-audit-log.md)
- [0018 Rate limiting per customer in Redis](adr/0018-rate-limiting.md)
- [0019 Tracing with OpenTelemetry and Jaeger](adr/0019-tracing-with-opentelemetry.md)
- [0021 Customer support sees data only after the customer says yes](adr/0021-support-access-with-customer-consent.md)
- [0022 Encrypted names and payees with OpenBao transit](adr/0022-field-encryption-with-openbao-transit.md)
