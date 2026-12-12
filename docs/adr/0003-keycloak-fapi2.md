# ADR 0003: Keycloak for FAPI 2.0, DPoP and PAR

Status: Accepted

## Context

The platform needs an authorization server that supports the FAPI 2.0 Security Profile: pushed authorization
requests (PAR), PKCE, and sender-constrained tokens through DPoP.

Keycloak 26.4 moved DPoP from preview to supported, implemented the final FAPI 2.0 Security Profile and Message
Signing specifications, and added client profiles for DPoP-bound clients (`fapi-2-dpop-security-profile`,
`fapi-2-dpop-message-signing`). PAR is supported. These are enforced declaratively through client policies.

## Decision

Use Keycloak 26.8 (pinned image tag) as the authorization server, with FAPI 2.0 enforced through client policies.

## Consequences

- The authorization-server side of FAPI 2.0 is configuration, not code.
- The resource-server side is ours: every API must verify the DPoP proof (`htm`, `htu`, `iat`, `jti`, signature)
  and that its key thumbprint matches the token's `cnf.jkt`, and must reject reused `jti` values (Redis).
  This lives in `libs/ktor-security`.
- FAPI 2.0 requires confidential clients, so the browser portal will use a backend-for-frontend rather than
  holding tokens itself.
