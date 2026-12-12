# Threat model

Scope: Keycloak, account-service, ledger-service, customer-portal, PostgreSQL, Kafka and Redis running locally with Docker Compose.
Method: STRIDE per trust boundary. Updated with every milestone.

## Assets

| Asset | Why it matters |
|---|---|
| Account data (IBAN, balance, owner) | Confidential customer financial data |
| Account balances and payments | Wrong numbers here mean money created or lost |
| Ledger history | The record of every movement; if it can be changed, nothing can be checked |
| Access tokens | Grant access to a customer's accounts until they expire |
| Portal sessions | A session id is as good as the customer's login while it lasts |
| Keycloak signing keys | Whoever holds them can mint valid tokens for any customer |
| Database credentials | Direct access around all API controls |
| Staff logins | A support or supervision login reaches other people's data |

## Trust boundaries

1. Client to Keycloak (login, token issuance)
2. Browser to the web container, and on to customer-portal (session cookie). The same for staff, to support-web and support-portal
3. Client to account-service and ledger-service (token and DPoP proof on every request)
4. Services to Keycloak (JWKS fetch)
5. Services to PostgreSQL / Kafka / Redis (internal Docker network)

## Threats and mitigations

| # | STRIDE | Threat | Mitigation | Status |
|---|---|---|---|---|
| T1 | Spoofing | Forged token, or token signed with another key | Signature verified against Keycloak JWKS by `kid`; tested with a forged-key token | Done |
| T2 | Spoofing | Algorithm confusion (`alg: none`, HS256 with public key) | Algorithm taken from the JWK, never from the token header | Done |
| T3 | Spoofing | Token from another issuer or meant for another API | Exact `iss` and required `aud` checks; both tested | Done |
| T4 | Spoofing | Stolen access token used by an attacker | Tokens are DPoP-bound (`cnf.jkt`). Each request needs a proof signed with the client's key; bearer use is rejected | Done |
| T5 | Elevation of privilege | Customer reads another customer's accounts (IDOR/BOLA) | Owner taken only from the validated `sub`; covered by unit, Testcontainers and smoke tests | Done |
| T6 | Elevation of privilege | Authenticated user without the right role | Role check per route returns 403; tested | Done |
| T7 | Tampering | SQL injection | jOOQ with bound parameters only; no string-built SQL | Done |
| T8 | Tampering / Repudiation | Log injection through `X-Request-Id` | Client ids validated against `^[A-Za-z0-9-]{8,64}$`, otherwise replaced | Done |
| T9 | Information disclosure | Stack traces or internals in error responses | Generic `internal_error` body; details only in server logs | Done |
| T10 | Information disclosure | Responses cached by intermediaries or browsers | `Cache-Control: no-store`, `X-Content-Type-Options: nosniff` | Done |
| T11 | Denial of service | Flooding Keycloak through unknown `kid` values | JWKS fetches cached and rate limited | Done |
| T12 | Denial of service | Password guessing | Keycloak brute-force detection (5 failures) | Done |
| T13 | Elevation of privilege | One compromised service reaches other services' data | Separate database and least-privilege user per service | Done |
| T15 | Spoofing | Captured DPoP proof sent again | `jti` stored in Redis with SET NX for the proof lifetime; proofs older than 60 s rejected | Done |
| T16 | Spoofing | Proof reused for another endpoint or method | `htm` and `htu` checked, `htu` against the configured public URL rather than the Host header | Done |
| T17 | Spoofing | Proof made for a different token | `ath` must be the hash of the presented access token | Done |
| T18 | Tampering | Authorization request changed or leaked through the browser | PAR required; the browser only carries a `request_uri` | Done |
| T19 | Spoofing | Stolen authorization code redeemed by someone else | PKCE S256 required, and the token request needs the client's signed assertion | Done |
| T20 | Spoofing | Leaked client secret | No shared secret. The client signs a JWT with its own key (private_key_jwt, ES256) | Done |
| T21 | Elevation of privilege | Third party gets more than the customer approved | Consent screen; the client only gets the `customer` role (full scope off) | Done |
| T22 | Tampering | Payment sent twice by a retry or a double click | `Idempotency-Key` required; advisory lock per key and a unique constraint; tested with parallel retries | Done |
| T23 | Tampering | Parallel payments spending more than the balance | Account rows locked with `FOR UPDATE`; `CHECK (balance_minor >= 0)`; tested with 25 parallel payments | Done |
| T24 | Elevation of privilege | Paying from someone else's account | Debit account must belong to the token's `sub`; answer is the same 404 as for an unknown account | Done |
| T25 | Elevation of privilege | Third party pays without the customer agreeing | `payments` scope required, granted only on the consent page | Done |
| T26 | Repudiation | Payment committed but never reaches the ledger | Transactional outbox; events sent at least once with an `event-id` for deduplication | Done |
| T27 | Tampering | Rounding errors from floating point amounts | Decimal strings in the API, whole øre in the database, max two decimals | Done |
| T28 | Tampering | Ledger history changed or deleted afterwards | Triggers refuse `UPDATE`, `DELETE` and `TRUNCATE` on entries and postings; tested | Done |
| T29 | Tampering | Entry that creates or destroys money | Deferred constraint trigger requires postings to sum to zero per currency; tested | Done |
| T30 | Tampering | Payment event delivered twice and booked twice | Unique `event_id` with `ON CONFLICT DO NOTHING`; tested with real Kafka and in e2e | Done |
| T31 | Repudiation | Event skipped by the consumer and never booked | Offsets committed only after the database commit, or after Kafka has taken the event on the dead letter topic; on other errors the consumer seeks back and retries | Done |
| T32 | Tampering | Balances in account-service drift from the ledger | A job in the ledger compares every account with account-service every 5 minutes; the same difference twice in a row is logged as an error and saved. Tested, and in e2e | Done |
| T33 | Denial of service | Broken event blocks the partition | Broken events, and events the database refuses for good, go to a dead letter topic with where they came from and why. Lost connections are still retried; tested with real Kafka and in e2e | Done |
| T34 | Information disclosure | XSS or a bad npm package reads the customer's tokens | Tokens stay in the portal backend (BFF); the browser only has an HttpOnly cookie; strict CSP | Done |
| T35 | Tampering | Cross-site request made with the customer's session cookie (CSRF) | `X-CSRF` header required on `/api` and logout, `Sec-Fetch-Site` checked, SameSite=Lax; tested | Done |
| T36 | Spoofing | Attacker's authorization code injected into the victim's login | `state` kept server side, compared in constant time, usable once; PKCE; nonce in the ID token; tested | Done |
| T37 | Spoofing | Mix-up: authorization response from another issuer | `iss` in the callback must equal the configured issuer (RFC 9207); tested | Done |
| T38 | Spoofing | Session fixation | New random session id made at every login | Done |
| T39 | Information disclosure | Copy of Redis used to take over sessions | Only hashes of session ids are stored; tokens need the DPoP and signing keys, which are only in the portal's memory | Done |
| T40 | Spoofing | Clickjacking the portal | `frame-ancestors 'none'` and `X-Frame-Options: DENY` | Done |
| T41 | Spoofing | Session left open after logout | Logout deletes the portal session and ends the Keycloak session; old cookie gives 401 in e2e | Done |
| T42 | Tampering | Portal payment sent twice after a timeout or a double click | The page makes one `Idempotency-Key` per payment and reuses it on retry; account-service replays the first result; tested in e2e | Done |
| T43 | Tampering | Extra fields in the page's payment request passed on to account-service | The portal parses the body strictly into known fields and builds a new request; tested | Done |
| T44 | Spoofing | Large payment from a session left open on a shared computer, or with a stolen refresh token | Payments above the limit need `auth_time` from the last 5 minutes (RFC 9470). The portal asks Keycloak for a new password login and checks `auth_time` in the ID token; tested and in e2e | Done |
| T45 | Elevation of privilege | Payment limit raised from a session left open, then a large payment made | Raising the limit needs `auth_time` from the last 5 minutes, the same as a large payment, and it can't go above the bank's limit. Lowering it needs nothing; tested and in e2e | Done |
| T46 | Information disclosure | Reading someone else's payments by guessing an account number | The history is looked up by account number and the token's owner together. Someone else's account answers 404 like one that doesn't exist; tested and in e2e | Done |
| T47 | Tampering | Account number or cursor from the page used to change the portal's call to account-service | The portal only lets through account numbers and cursors that match a strict pattern, before building the URL; tested | Done |
| T48 | Tampering | Event on the dead letter topic sent back to another topic by changing its headers | dlt-replay only sends to the topic the dead letter topic belongs to and ignores what the headers say; tested | Done |
| T49 | Information disclosure | Every account's balance read through account-service's internal endpoint | Needs the `reconciler` role, which only the ledger's own client has (`fullScopeAllowed` off). The token is DPoP-bound and the answer has no owner data; customers get 403 in e2e | Done |
| T50 | Information disclosure | Reconciliation status shows which accounts differ | `/health/reconciliation` gives status, time and counts only. Accounts and amounts are in the log and the ledger's database | Done |
| T51 | Elevation of privilege | Admin password in the test setup used for more than registering a key | The e2e run doesn't log in as admin. The fintech client publishes its own key on a JWKS URL that Keycloak fetches, and the e2e service doesn't get the admin password | Done |
| T52 | Tampering | Made-up payment event written to Kafka and booked by the ledger | Kafka needs a client certificate from the local CA on every listener outside its own container, and ACLs on the name in it decide who writes where. Only account-service, dlt-replay and the e2e tool may write payment events; e2e checks that no certificate, no TLS and a write without an ACL are refused | Done |
| T53 | Information disclosure | Anyone on the network reads every payment event | Reading a topic needs a user with a Read ACL on it | Done |
| T54 | Spoofing | DPoP replay keys deleted in Redis so a captured proof works again | Redis logs a client in by its certificate and its default user is off. account-service and the ledger may only `SET` new `dpop:jti:*` keys, not read or delete them; tested against the real ACLs, and e2e checks that a client without a certificate is refused | Done |
| T55 | Denial of service | Portal sessions deleted or read by something else on the network | Only the portal's Redis user can use `portal:*` keys; tested | Done |
| T56 | Information disclosure | Payment events or sessions read off the Docker network | Kafka and Redis only take TLS. The certificates come from a local CA whose key is deleted after use, and the clients trust only that CA and check the host name; e2e checks that both refuse a client without TLS | Done |
| T57 | Information disclosure | Balances and payments read off the Docker network between the services and Postgres | Postgres only takes TLS from outside its container (`hostnossl ... reject`), and the services and Keycloak check its certificate with `sslmode=verify-full`; e2e checks that a login without TLS is refused | Done |
| T58 | Spoofing | Kafka or Redis password copied from an environment variable or a log and used elsewhere | No passwords for Kafka or Redis. Each client has its own certificate, and its key is only in that client's volume | Done |
| T59 | Information disclosure | Password, authorization code, tokens or session cookie read between the browser, Keycloak, the portal and the services | HTTPS on every port, with certificates from the local CA; plain HTTP is off. The services trust only that CA, and the realm's redirect URIs, issuer and every JWKS URL, the fintech client's too, are https | Done |
| T60 | Information disclosure | Portal session cookie sent over plain HTTP | The cookie has Secure, HttpOnly and SameSite=Lax; e2e checks all three | Done |
| T61 | Tampering | Keycloak running with development settings | Keycloak runs with `start`: HTTPS only, strict hostname, no dev defaults | Done |
| T62 | Elevation of privilege | Token taken from one service used at the other | Each token has one service in `aud`. The clients log in for both, then narrow a refresh to each service; the ledger's token has no `payments` scope. e2e checks that each service refuses the other's token | Done |
| T63 | Repudiation | Customer or client denies a payment, or a refused one leaves no trace | Every payment, refused payment, limit change and request that needed a new login is written to an audit log with `sub`, `azp` and request id. Changes are written in the same transaction as the audit row; tested against Postgres | Done |
| T64 | Tampering | Audit entries changed or removed afterwards | Append-only trigger, and a hash chain that `/health/audit` checks. Every entry is also copied to an append-only Kafka topic only account-service may write; e2e checks every hash in the copy | Done |
| T65 | Information disclosure | A fintech reads what the customer did in the bank's own app | `/activity` only answers tokens issued to the customer portal; e2e checks that the fintech gets 403 | Done |
| T66 | Denial of service | One customer or fintech floods the services, or uses a stolen token to try many account numbers | Each service counts reads and writes per `sub` in Redis and answers 429 over the limit, refused requests included. Each service's Redis user can only touch its own counters; tested and in e2e | Done |
| T67 | Denial of service | Many logins started on the portal, each making a PAR request and a Redis entry | `/login` is limited per client address; tested | Done |
| T68 | Tampering | Made-up spans sent to Jaeger to hide or fake what happened | OTLP only takes TLS with a client certificate from the local CA; e2e checks that a client without one is refused | Done |
| T69 | Information disclosure | Tokens or customer data read from traces | The agent records no headers or bodies, and takes values out of SQL. URLs have account numbers, so Jaeger only listens on 127.0.0.1 | Done |
| T70 | Tampering | Made-up metrics sent to Prometheus to hide a backlog or calm an alert | OTLP only takes TLS with a client certificate from the local CA, and only from the services on Prometheus's list; e2e checks that a client without one is refused | Done |
| T71 | Denial of service | Requests made to create new metric series until Prometheus runs out of memory | Metric attributes only take values from fixed lists, never from the request | Done |
| T72 | Information disclosure | Someone reads the dashboards to learn about the bank's traffic | Prometheus isn't published and needs a client certificate; Grafana only lets in Keycloak users with one of its client's roles, has no login form or basic auth, and only listens on 127.0.0.1; e2e checks that a customer and the admin password are turned away | Done |
| T73 | Information disclosure | A customer's open portal is told about money that came in to someone else | The portal only passes on events where the session's `sub` is the receiver, and the stream needs the session cookie and the `X-CSRF` header; tested, and e2e checks that Kari only hears about Ola's payments to her | Done |
| T74 | Elevation of privilege | The portal's token for Keycloak's account API is used to change the customer's profile or password | The token comes from a refresh narrowed to the `consents` scope, and the portal client only maps `view-applications` and `manage-consent` into it, not `manage-account`; the portal only calls the consent endpoints with it | Done |
| T75 | Spoofing | A fintech keeps using a customer's account after the customer took its access back | Withdrawing the consent in the portal makes Keycloak refuse the fintech's refresh token, checked in e2e. Access tokens it already has run out within five minutes | Done |
| T76 | Information disclosure | Someone with the repo or a copy of the machine's files finds the passwords | No password is in the repo or in `.env`. OpenBao makes them on the first start and keeps them encrypted on its volume; each container logs in with its own client certificate and only gets what its policy allows. e2e checks that e2e's certificate can't log in as account-service or read Keycloak's secrets | Done |
| T77 | Elevation of privilege | A stolen database password is used for a long time | account-service and ledger-service log in as users OpenBao made for one hour, and switch to the role that owns their tables. The owner roles can't log in. OpenBao drops the user and ends its connections when the lease runs out or is revoked, which e2e checks | Done |
| T78 | Information disclosure | Customer support reads customers' data without a reason, or a stolen support login reads everyone's | Support sees nothing from the role alone. They ask with the customer's account number, a case and a reason, and only see anything after the customer says yes in the bank's app, for 30 minutes, read only, with numbers cut down and messages left out. Every step and every page is in the audit log and shown to the customer (ADR 0021); tested and in e2e | Done |
| T79 | Spoofing | A staff password is guessed or phished | Staff log in with a password and a one-time code, and account-service refuses staff tokens without `acr` `mfa` or from another app; tested, and e2e checks that the password alone doesn't get in | Done |
| T80 | Repudiation | Support or supervision denies having looked | Requests, answers and every read are audited in the same transaction as the change, and the auditor's own reads of the log are logged too | Done |
| T81 | Elevation of privilege | Support finds out which account numbers exist by asking for access | An unknown number and their own account give the same answer, and each refused request is audited | Done |
| T82 | Information disclosure | A backup or someone who can read the tables sees customers' account names and saved payees | Encrypted with OpenBao's transit engine before they reach Postgres, with a key per customer that never leaves OpenBao (ADR 0022); tested against Postgres | Done |
| T14 | Tampering | Compromised build tooling, package, image or action | Gradle distribution and every jar checked by SHA-256 (`verification-metadata.xml`). Images pinned by digest, actions by commit, npm runs no install scripts. Dependabot proposes updates and CI with e2e checks them | Done |

## Accepted risks (local development only)

These are deliberate shortcuts for a one-command local setup. Each must be closed before anything resembling
a shared or production environment.

| Risk | Why accepted now | Planned fix |
|---|---|---|
| OpenBao's unseal key is on a Docker volume | Only openbao-init mounts it, and no root token is kept: each run makes one from the key and revokes it. Anyone with the Docker host can still read the volume | Auto-unseal with a cloud KMS or an HSM, and more than one key holder |
| Keycloak still has a fixed database password | It is random and in OpenBao, but Keycloak can't take a new one while it runs | Rotate it with a restart, or a database plugin in Keycloak that asks OpenBao |
| No revocation list for the certificates | They last 30 days and are made again with a new CA when one has less than 7 days left. `RENEW_CERTS` makes a new CA at once, and nothing trusts the old one after that | cert-manager or a secrets manager, with revocation |
| The browser doesn't trust the local CA by itself | A CA made per stack can't be in browsers already. `backend/infra/certs/trust-ca.ps1` trusts it for your Windows user and removes the one before | Certificates from a CA the browser trusts, like a company CA or Let's Encrypt for a real domain |
