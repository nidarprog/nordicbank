# ADR 0006: Customer portal with a backend for frontend

Status: Accepted

## Context

Customers need a web page to see their accounts. The usual quick way is a single page app that logs in
with Keycloak itself (public client, PKCE) and keeps the tokens in the browser.

Tokens in the browser can be read by any script that runs on the page. One XSS bug, or one bad npm
package, and the attacker has a token for the customer's accounts. DPoP doesn't help much there, because
the key would sit in the same browser. The IETF draft "OAuth 2.0 for Browser-Based Applications" recommends
a backend for frontend (BFF) for apps like this.

## Decision

The portal is one deployable in `services/customer-portal`: a small Ktor backend that serves the React
build and does the OAuth work.

- The backend is a confidential client. It logs in with PAR, PKCE and private_key_jwt, and its tokens are
  DPoP-bound, the same as the fintech client. It has no client secret. Its signing key and DPoP key are
  made at startup, kept in memory only, and Keycloak reads the public key from `/.well-known/jwks.json`.
- Tokens are stored in Redis under a hash of the session id. The browser only gets the session id in a
  cookie that is HttpOnly and SameSite=Lax.
- `state`, `nonce` and the PKCE verifier are kept server side and can only be used once. The callback
  checks `state` and `iss`, and the ID token is verified before a session is made. A new session id is
  made on every login.
- Every `/api` call and the logout need an `X-CSRF` header, and `Sec-Fetch-Site` must be `same-origin` when
  the browser sends it.
- Pages are served with a strict Content Security Policy: only the portal's own scripts and styles.
- Logout ends the Keycloak session too, not just the portal's.

## Alternatives

- SPA as a public client with tokens in memory. Simpler, but any script on the page can use the tokens.
- Tokens in the browser, with the DPoP key in a non-extractable WebCrypto key. Better, but a script on
  the page can still ask the browser to sign proofs while the page is open.
- A general API gateway in front of everything. More moving parts than one portal needs now.

## Consequences

- The portal holds state. Sessions live in Redis, so more than one instance can run, but they would need to
  share keys, or every instance would have to refresh tokens made by the others.
- A restart makes new keys. Old sessions keep working: the stored token is bound to the old DPoP key, so
  the portal refreshes it, and the new token is bound to the new key.
- Someone who only gets a copy of Redis can't use the tokens in it. Using them needs the DPoP key, and
  refreshing them needs the signing key. Both are only in the portal's memory.
- Locally the cookies are not marked Secure because everything is plain HTTP. `SECURE_COOKIES=true`
  turns it on.
