# ADR 0015: One access token per service

Status: Accepted

## Context

The portal and the fintech client called account-service and the ledger with the same access token, which
had both services in `aud`. Each service checks that its own name is in `aud`, so a token taken from one
service, for example from its logs or from a bug in it, would also have worked at the other one. DPoP makes
that harder, since the key is needed too, but the token still allowed more than the call it was used for.

RFC 8707 (resource indicators) is the standard way to ask for a token for one service. Keycloak 26.8 doesn't
support it: it ignores the `resource` parameter and puts every audience in the token anyway. Keycloak's
token exchange can narrow `aud` too, but it needs the client itself in the token's `aud` and its own
permissions set up.

## Decision

Each service has a client scope with the same name (`account-service`, `ledger-service`) that adds it to
`aud`. The clients have no audience mappers of their own any more, and the scopes are optional, so a token
only gets the services that were asked for.

- The login asks for both scopes, so the refresh token covers both.
- Right after the code exchange the client does two refreshes, one with `scope` narrowed to each service.
  Keycloak lets a refresh ask for less than the login got, and leaves the rest out of the access token. The
  refresh token it gives back still has the full scope.
- account-service's token also has `payments`. The ledger's token doesn't, since the ledger only reads.
- The portal keeps both tokens in the session and refreshes both together. The token from the code
  exchange is never sent to a service.
- `payments` is now optional for the portal too, and asked for at login, so it can be left out of the
  ledger's token.

The ledger's own client (for the reconciliation job) already had only account-service as audience.

## Alternatives

- Resource indicators. The right standard, but Keycloak doesn't support them yet. When it does, the client
  can send `resource` instead of the scope, and the services don't change.
- Token exchange. Works in Keycloak 26.2 and later, but it is a heavier setup for the same result, and the
  portal's token would need the portal itself in `aud`.
- A separate login per service. The customer would log in twice.

## Consequences

- A token taken from one service is refused by the other. e2e checks it both ways, and that each token has
  only one audience.
- The token from the code exchange still has both services in it. It only exists between Keycloak and the
  client, which drops it.
- Two refreshes at login and when the tokens run out, instead of none or one. Both are short calls to
  Keycloak.
- The refresh token still covers both services. It only works together with the client's own key, which
  never leaves the client.
- Sessions saved by the portal before this change don't fit the new shape. They count as logged out, so the
  customer logs in again once.
- A change to the realm still needs `docker compose down -v`.
