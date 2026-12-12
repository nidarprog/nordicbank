# ADR 0014: HTTPS everywhere and Keycloak in production mode

Status: Accepted

## Context

Kafka, Redis and Postgres had TLS (ADR 0012 and 0013), but everything over HTTP was still plain: the
browser to the portal and to Keycloak, the services to Keycloak, the ledger and the portal to the services.
That is where the passwords, the authorization codes, the tokens and the session cookie go. Keycloak ran in
`start-dev`, which turns off things a real setup has, like the strict hostname and HTTPS. The portal's
cookies had no Secure flag, because a Secure cookie isn't sent over plain HTTP.

## Decision

Everything over HTTP is HTTPS with certificates from the local CA, and Keycloak runs with `start`.

- `make-certs.sh` gives Keycloak its own certificate, and each service's certificate (the one it already
  used for Kafka and Redis) is now also its HTTPS certificate, with its service name and `localhost` in it.
- Keycloak runs with `start`, HTTPS on 8443 and plain HTTP off. Its management port (9000, health) stays
  plain inside the container, since it isn't published and the health check can't do TLS. Keycloak trusts the
  local CA for Postgres and for the services' JWKS URLs.
- account-service, ledger-service and the portal serve HTTPS on 8443 from a PKCS12 keystore. Plain HTTP is
  off unless `HTTP_PORT` is set by hand.
- The Java containers trust only the local CA, through `javax.net.ssl.trustStore`. None of them calls
  anything outside the stack.
- The portal sets Secure on its cookies. e2e checks that the session cookie has it.
- Kafka UI serves HTTPS with its own certificate.
- The public URLs, the issuer and the redirect URIs in the realm are `https://localhost:...`.

## Alternatives

- A reverse proxy (Traefik, Caddy, nginx) in front that ends TLS. One place for certificates, but the
  traffic behind it would still be plain, and the services would have to trust forwarded headers for the
  scheme in DPoP's `htu`.
- mkcert for the browser certificates. Installs its CA in the browser automatically, but it's another tool
  to install, and the stack should start with Docker alone.
- Keep `start-dev`. It's quicker to start, but then the setup that gets tested isn't the one that would run.

## Consequences

- The browser doesn't know the local CA, so it warns the first time. Either accept the warning, or trust
  the CA on your own machine; see the README. The CA's key is deleted after use, so trusting it lets nothing
  else in, but it changes with every `docker compose down -v`.
- The keystores need a password for Java to open them (`TLS_STORE_PASSWORD`). It protects nothing the
  volume doesn't.
- Keycloak takes longer to start, since `start` builds its configuration first.
- A change to the realm still needs `docker compose down -v`.
- At first e2e still served the fintech client's public key over plain HTTP on `e2e:8080`. It now serves
  it over HTTPS on `e2e:8443` with its own certificate, like the other JWKS URLs.
