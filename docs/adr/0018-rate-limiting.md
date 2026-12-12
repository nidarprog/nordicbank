# ADR 0018: Rate limiting per customer in Redis

Status: Accepted

## Context

Nothing stopped one customer, or a fintech holding a customer's token, from sending as many requests as it
liked. Every request costs a DPoP check in Redis, a database query and often an audit row. A buggy client
retrying in a loop, or a stolen token used to walk through account numbers, would only show up in the logs.

The portal's `/login` is open to anyone. Each call makes a PAR request to Keycloak and a pending login in
Redis, before anyone has typed a password. Keycloak's brute-force detection only counts wrong passwords.

## Decision

account-service and ledger-service count every authenticated request against the token's `sub`, in Redis, in
fixed one-minute windows. Reads (GET) and writes are counted apart: 120 reads and 20 writes a minute by
default, set with `RATE_LIMIT_READS_PER_MINUTE` and `RATE_LIMIT_WRITES_PER_MINUTE`. Over the limit the
service answers 429 with `Retry-After` and `{"error":"rate_limited"}`.

The count runs right after the token and the DPoP proof are checked and before the route. So refused
requests, like a payment without the `payments` scope, count too, and a request without a valid token is a
401 and counts against no one.

The counter key is `ratelimit:<service>:<rule>:<sub>:<window>`. INCR adds one and PEXPIRE lets it go when the
window is over, so nothing has to be cleaned up. Each service has its own prefix, and its Redis user may only
INCR and PEXPIRE keys under it (an ACL selector). One service can't use up or reset another's counters.

The portal passes a 429 from the services on to the page, with the same `Retry-After`, and the page tells the
customer to wait a minute. The session is kept. `/login` is limited to 20 a minute per client address, in
`portal:ratelimit:*`.

If Redis can't be reached, the request goes through and a warning is logged. The DPoP check needs Redis
anyway, so in practice nothing gets through without it.

## Alternatives

- Ktor's own RateLimit plugin. It counts in memory, so with two instances of a service each customer would
  get twice the limit, and a restart resets it.
- Sliding windows or a token bucket. Smoother at the edges of a window, where fixed windows let through up to
  twice the limit in a short burst. Needs a Lua script or a sorted set. Not worth it at this scale.
- Limiting at a gateway or proxy in front of the services. That is where it would also go in a real setup,
  for limits by IP before anything reaches the services. There is no gateway here, and the per-customer
  limit needs the verified `sub` anyway.
- Limiting per client (`azp`) as well. A fintech with many customers would need a much higher limit than one
  customer. Left for when there are real fintech clients.

## Consequences

- One more Redis round trip per request.
- The portal's login limit is per address. Behind a proxy or NAT every user would share one address, so it
  would need the address from a trusted `X-Forwarded-For`. In compose, the browser comes in through Docker's
  port mapping, so everyone on the host counts as one.
- Failing open means Redis being down turns rate limiting off. Failing closed would turn the bank off.
- e2e checks that a customer gets 429 after too many writes, and can still read.
