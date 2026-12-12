# ADR 0009: A reconciliation job in the ledger

Status: Accepted

## Context

account-service keeps a balance per account and the ledger sums postings. They should always agree, but
until now only the e2e run checked it, and only when someone ran it. A bug in either service, an event that
went to the dead letter topic and was never sent back, or a change made by hand in a database would go
unnoticed.

## Decision

ledger-service runs a job every 5 minutes (30 seconds in Compose) that compares every account.

- It reads all balances from a new `GET /internal/balances` in account-service. That endpoint needs the
  `reconciler` realm role and returns account id, IBAN and balance, nothing about the owner.
- The ledger logs in with client credentials as its own Keycloak client, `ledger-service`. Like the portal
  it signs a client assertion with a key that only lives in memory and publishes the public key on
  `/.well-known/jwks.json`. The token is DPoP-bound, so account-service checks it the same way as any
  other. The client has `fullScopeAllowed` off and only the `reconciler` role mapped.
- The ledger books a payment a moment after account-service, so a payment on its way shows up as a
  difference. Only the same difference two runs in a row counts as a mismatch. An account with steady
  traffic has different numbers every run, so it doesn't raise false alarms.
- Every run is saved in `reconciliation_run`, with one row per mismatch in `reconciliation_mismatch`.
  Mismatches are logged as errors with account and amounts.
- `GET /health/reconciliation` shows the last run as status, time and counts only. It is meant for
  monitoring and has no login, so it says nothing about which accounts differ or by how much.

## Alternatives

- Comparing inside the database, with the ledger reading account-service's tables. Simpler, but it breaks
  the rule that each service owns its database.
- account-service pushing a balance snapshot to Kafka. Avoids the new role, but the snapshot and the
  events race each other on the topic and the job gets harder to reason about.
- Running the job outside the services, as a cron job. Needs its own deployment and credentials for both
  sides. The ledger already has the data on one side.

## Consequences

- The ledger now calls account-service, so there is a dependency the other way from the events. If
  account-service is down, the run fails, is logged, and the next one tries again.
- A new client and role in Keycloak. An existing local Keycloak database doesn't pick them up from the
  realm file; `docker compose down -v` starts it fresh.
- The service account can read every balance in the bank. That is the point of it, so the role is mapped to
  that one client only, and the endpoint returns no owner data.
- A mismatch is only logged and shown on the status endpoint. Nobody is alerted yet.
