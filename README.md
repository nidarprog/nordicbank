# nordicbank

Backend for a made-up bank, written in Kotlin and Ktor. I'm using it to learn how banks secure their APIs
(OAuth 2.0, OIDC, FAPI 2.0) and how the rest fits together: Kafka, Postgres, a proper ledger.

There are no real customers or money here. Everything is test data.

## What's in it

- Login the FAPI 2.0 way: PAR, PKCE, `private_key_jwt` and DPoP-bound tokens. No password grant and no
  client secrets. Each token is for one service only.
- account-service with accounts and payments. Payments have idempotency keys and go to Kafka through an
  outbox. Payments above 10 000 kr, or raising your own limit, need a login from the last 5 minutes.
- ledger-service, a double-entry ledger fed by the payment events. The database refuses entries that don't
  balance and any change to old ones. Events it can't book go to a dead letter topic, and a job checks every
  account against account-service.
- A customer portal: a React page in its own container, and a backend that keeps the tokens. The browser only
  gets an HttpOnly cookie.
  It has payments, transfers between your own accounts, history with search and receipts, your own activity
  log, saved payees, the payment limit, the apps you have let in (and taking that back), and a dark mode.
  When money comes in while the page is open, it says so right away. It works on a phone too.
- HTTPS everywhere, Keycloak in production mode. Kafka and Redis log every service in by its own client
  certificate, with ACLs on what each may touch. Postgres only takes TLS.
- An audit log of who did what, with a hash chain and a copy on Kafka, so a changed or missing entry shows.
- Rate limits per customer, counted in Redis, so one client can't flood the services.
- Tracing with OpenTelemetry and Jaeger. A payment is one trace from the portal through Kafka to the ledger.
- Metrics in Prometheus and a Grafana dashboard. Alerts for a stuck outbox, ledger mismatches, dead letters
  and errors are mailed to operations, which locally means Mailpit.
- Every dependency pinned and checked: jars by SHA-256, images by digest, actions by commit.
- The same stack on Kubernetes, from a Helm chart, rolled out by Argo CD and promoted by Kargo. It runs in
  Docker too, so there is still nothing to install.
- 109 end-to-end checks that run the whole flow, including the attacks that should be stopped.

The [threat model](docs/threat-model.md) lists what is covered and what isn't. The
[architecture](docs/architecture.md) and the [ADRs](docs/adr) explain the choices.

## Running locally

You need Docker. There is nothing to set up first:

    docker compose up --build -d --wait

Or start it with the script, which does the same and then prints every address and how to log in:

    .\dev.ps1        # Windows PowerShell
    sh dev.sh         # Linux, macOS or Git Bash

Add `--logs` to follow the logs of all the containers after the addresses. Ctrl+C stops following, the stack
keeps running. Without the script, `docker compose logs -f` does the same, or `docker compose logs -f web` for
one container.

The passwords are not in the repo or in `.env`. On the first start OpenBao makes a random one for each, and the
containers fetch theirs when they start, logging in with their own client certificate. The account and ledger
services don't have a fixed database password at all: OpenBao makes a database user for them that lasts an
hour, and they get a new one before it runs out.

First run takes a few minutes. Then test all of it with one command:

    docker compose --profile test run --rm --build tests

It starts the stack if it isn't running and runs, one after the other:

- e2e, the end-to-end checks against the running stack
- Playwright, the portal in a real browser on desktop and phone size
- `./gradlew build`, with the unit and Testcontainers tests, detekt and ktlint, in a container

It stops at the first that fails and says which. The same containers are used again on the next run, so to
see what the last run printed:

    docker compose --profile test logs --tail 300 e2e playwright gradle

Each one also runs on its own, for example `docker compose run --rm --use-aliases e2e`. `--use-aliases` lets
Keycloak reach the e2e container as `e2e`, where it serves the fintech client's public key.

Then open https://localhost:3000 and log in as one of the test users to see the customer portal. Each user
belongs to one app, and the others turn them away. The passwords are in OpenBao, in `secret/test-users`, in the
field in the first column:

| Field | Log in as | Where | Who |
| --- | --- | --- | --- |
| `kari` | `kari.nordmann` | customer portal, https://localhost:3000 | customer |
| `ola` | `ola.nordmann` | customer portal, https://localhost:3000 | customer |
| `bankid` | `14838540296` (Kari) or `21897951344` (Ola) | customer portal, "Sign in with BankID" | customer, through the BankID simulator |
| `drift-admin` | `drift.admin` | Grafana, https://localhost:3001 | operations |
| `stotte` | `stotte.per` | support app, https://localhost:3003 | customer support |
| `tilsyn` | `tilsyn.anne` | support app, https://localhost:3003 | supervision |

The `bankid` password is the same for every BankID user. `02869262571` is someone with no account at the bank,
so the portal turns them away. `stotte.per` and `tilsyn.anne` also need a one-time code: add `stotte-otp` or
`tilsyn-otp` to an authenticator app as a TOTP key (SHA1, 6 digits, 30 seconds).

Keycloak keeps one login per browser for all the apps, so after logging in as Kari, Grafana sends you back as
Kari and turns her away. Use a private window for the second user, or log out first. The Keycloak admin console
on https://localhost:8443/admin/ is another realm, with only `admin` (password in `secret/keycloak/admin`).

To read the passwords, get a token and log in to the OpenBao UI on https://localhost:8200 with it:

    docker compose run --rm openbao-init token

The token is valid for eight hours. Keycloak only reads the passwords when it imports the realm into an empty
database, so after changing one in OpenBao run `docker compose down -v`, which also makes new ones.

Everything is HTTPS with certificates from a CA the stack makes on the first start, so the browser warns
about it. To trust the CA on Windows, for your own user:

    powershell -ExecutionPolicy Bypass -File backend/infra/certs/trust-ca.ps1

It also removes the CA it trusted before. Chrome and Edge use that store, Firefox has its own. The CA's key is
deleted once it has signed the certificates, so trusting it lets nothing else in.

The certificates last 30 days. When one has less than 7 days left, the next start makes a new CA and new
certificates for everything, and then `trust-ca.ps1` should be run again. Nothing trusts the old CA after
that, so it is also how to take the certificates back, for example if a key has leaked:

    docker compose down
    $env:RENEW_CERTS="1"; docker compose up -d --wait; Remove-Item Env:RENEW_CERTS

Stop the stack first. A service that is running keeps the old certificate until it starts again.

Once it's up:

| What | Address | Notes |
| --- | --- | --- |
| Customer portal | https://localhost:3000 | `kari.nordmann` or `ola.nordmann` |
| Support app | https://localhost:3003 | `stotte.per` or `tilsyn.anne`, with a one-time code |
| Keycloak | https://localhost:8443/admin/ | the admin console. The portal and Grafana send you here to log in |
| Grafana, the metrics | https://localhost:3001 | log in through Keycloak as `drift.admin` |
| Mailpit, Grafana's alert mails | https://localhost:8025 | |
| OpenBao, the secrets | https://localhost:8200 | token from `docker compose run --rm openbao-init token` |
| Kafka UI | https://localhost:8090 | |
| Jaeger, the traces | https://localhost:16686 | |
| account-service | https://localhost:8081 | API only, wants a DPoP-bound token |
| ledger-service | https://localhost:8082 | API only, wants a DPoP-bound token |
| Postgres | localhost:5432 | TLS only, see below |
| Kafka | localhost:29092 | TLS with a client certificate |

There is no password grant, so you can't just get a token with curl. The API also wants a fresh DPoP proof
on every request. `backend/tools/e2e` shows how a client does it.

To reach Postgres from the host, copy the CA out as above and connect with `sslmode=verify-full`.

Events the ledger couldn't book end up on a dead letter topic. To see them, and to send one back once the
problem is fixed:

    docker compose run --rm dlt-replay list
    docker compose run --rm dlt-replay replay 2:4

`docker compose down -v` stops everything and deletes the data.

### On Kubernetes

The same stack runs on Kubernetes too: k3s in a container, the chart in `backend/deploy/helm/nordicbank` with
a values file for dev, test and prod, Argo CD with an app of apps to roll it out and Kargo to promote each new
build from one environment to the next. Stop the compose stack first, since both use the
same ports, then:

    .\k8s.ps1        # Windows PowerShell
    sh k8s.sh         # Linux, macOS or Git Bash

The addresses are the same, plus Argo CD on https://localhost:9443 and Kargo on https://localhost:9444. The
first start takes 30 to 60 minutes and Docker needs about 8 GB of memory. See
[docs/kubernetes.md](docs/kubernetes.md) for how it works and the commands.

CI also publishes each build on main: the images to ghcr.io and the charts to a chart repository on GitHub
Pages. With `NORDICBANK_SOURCE=github` the cluster builds nothing itself; Kargo picks up each new build from
GitHub and rolls it out.

## What it looks like

Screenshots from a local run, after `docker compose up` and an e2e run.

The portal before login. The button sends you on to Keycloak with PAR and PKCE:

![The portal before login](docs/images/portal-start.webp)

Keycloak's login page in the nordicbank realm:

![The Keycloak login page](docs/images/keycloak-login.webp)

The NordicBank dashboard in Grafana, after an e2e run and a few payments in the portal:

![The NordicBank dashboard in Grafana](docs/images/grafana-dashboard.webp)

Mailpit's inbox. Grafana mailed the dead letter alert when the e2e run put a broken event on the payment
topic, and the all clear once it had been replayed:

![Grafana's alert and the all clear in Mailpit](docs/images/mailpit-inbox.webp)

The alert mail itself:

![Grafana's dead letter alert in Mailpit](docs/images/mailpit-alert.webp)

Kafka UI with the local cluster online, reached over TLS with its own client certificate:

![Kafka UI with the nordicbank-local cluster](docs/images/kafka-ui.webp)

OpenBao's secrets. The passwords for Postgres, Keycloak, Grafana and the test users are here, not in `.env`.
account-service and ledger-service have none of their own, OpenBao gives them a database user that runs out:

![The secrets in OpenBao](docs/images/openbao-secrets.webp)

## What e2e checks

It logs the test users in the way a fintech app would and calls the API. It checks that replayed or stolen
tokens, tokens for the other service, double payments and overdrafts are refused. Then that the ledger booked
the payment and agrees with the account balances, that a broken event ends up on the dead letter topic without
stopping the ledger, and that the reconciliation job finds nothing wrong. It also checks that Kafka, Redis and
Postgres refuse clients without TLS or a certificate, and that the audit log and its copy on Kafka hold, and
that a customer sending too many payments gets 429, that a payment is one trace in Jaeger, and that the
metrics reach Prometheus and Grafana. Last it goes through the portal: login, payments, a notice when money
comes in, saved payees, taking back a fintech's access, session, logout, a large payment that needs a new
login, the payment limit and the history.

The Playwright tests click through the portal the way a customer does: log in through Keycloak's form, pay,
transfer, find the payment and its receipt in the history, save a payee and pick it when paying, get the
notice when Ola pays Kari, dark mode, the apps tab, logout, and the history as blocks on a phone.

CI runs the build, e2e and the Playwright tests on every push.

## Tech stack

| Area | Choice |
|---|---|
| Language and runtime | Kotlin 2.4 on Java 21 LTS |
| Services | Ktor 3 (Netty), kotlinx.serialization |
| Frontend | React 19, TypeScript, Vite |
| Browser tests | Playwright (Chromium) |
| Data | PostgreSQL 18, jOOQ, HikariCP, Flyway |
| Messaging | Apache Kafka 4 (KRaft) |
| Identity | Keycloak 26 (OAuth 2.0, OIDC, FAPI 2.0) |
| Replay protection, sessions and rate limits | Redis |
| Tracing and metrics | OpenTelemetry, Jaeger, Prometheus, Grafana |
| Quality | Kotest, MockK, Testcontainers, ktlint, detekt |
| Delivery | Docker Compose, GitHub Actions, Dependabot |
| Kubernetes | k3s, Helm, Argo CD, Kargo |

## Layout

The backend and the frontend are apart. The frontend only talks to the backend over its API.

    backend/                          a Gradle build of its own
      services/account-service        accounts and payments, the API for any client (FAPI 2.0, DPoP)
      services/ledger-service         double-entry ledger fed by payment events
      services/customer-portal        the web page's backend: logs the customer in, keeps the tokens, /api
      libs/ktor-security              token and DPoP validation shared by the services
      libs/service-kit                database, health, OpenBao and HTTP setup shared by the services
      libs/kafka-kit                  Kafka connection shared by the services and tools
      tools/e2e                       end-to-end checks against a running stack
      tools/dlt-replay                lists the ledger's dead letter topic and sends events back
      infra/                          Keycloak realms, db init, certificates, OpenBao, Kafka and Redis users
                                      and ACLs, the OpenTelemetry agent, Jaeger, Prometheus and Grafana
      deploy/                         the Helm charts (the stack, and the environments as app of apps with
                                      the Kargo pipeline), the deploy step for Kubernetes and CI's release
    frontend/
      web/                            the customer portal's React page, served by nginx
      tests/                          the page in a real browser (Playwright)
    compose.yaml                      runs all of it
    compose.k8s.yaml                  runs all of it on Kubernetes, with Argo CD and Kargo
    docs/                             architecture, threat model, ADRs

The web page reaches its backend through nginx in the same container as the page, so the browser only sees
one origin. Another frontend, like a mobile app or a partner's, uses the API of account-service and
ledger-service directly, with its own OAuth client in Keycloak. That is the same API the fintech client in
`backend/tools/e2e` uses.

## Building

The backend, from `backend/`:

    ./gradlew build

Needs Java 21. Without Java on the host, `docker compose run --rm --no-deps gradle` does the same in a
container. The Testcontainers tests need Docker running. Gradle checks every dependency against
`backend/gradle/verification-metadata.xml`, so after adding or upgrading one, write it again with:

    ./gradlew --write-verification-metadata sha256 build installDist

The frontend, from `frontend/web/`, with the stack running:

    npm ci
    npm run dev

That serves the page on http://localhost:5173 and sends its API calls to the stack on https://localhost:3000.

## Not done

These are fine for running locally, but would have to change before anything shared:

- OpenBao's unseal key is on a Docker volume, not in a KMS or an HSM.
- A certificate can only be taken back by making a new CA for all of them. There is no revocation list.
- Trusting the local CA is a step you do yourself, and Firefox needs it done in its own store.
