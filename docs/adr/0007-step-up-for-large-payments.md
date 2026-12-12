# ADR 0007: A new login for large payments

Status: Accepted

## Context

A portal session lives as long as the customer uses it, and the refresh token keeps it going. Someone who
sits down at a computer where the customer is still logged in, or who gets hold of the session some other
way, can pay as much as the balance allows. Banks usually ask for the password again before a large
payment. PSD2 calls this strong customer authentication.

## Decision

account-service decides when a new login is needed, since it is the one that moves the money and every
client goes through it.

- Payments above `STEP_UP_THRESHOLD_MINOR` (default 10 000 kr) need `auth_time` in the access token to be
  at most `STEP_UP_MAX_AGE_SECONDS` old (default 300).
- Otherwise it answers 401 with `error="insufficient_user_authentication"` and `max_age` in
  `WWW-Authenticate`, as in RFC 9470.
- The portal asks Keycloak for `max_age=0` and `prompt=login` on `/login?step_up=1`. `max_age` alone was
  not enough in testing: Keycloak counts in whole seconds, so a login in the same second got through
  without the password.
- The portal checks `auth_time` in the ID token itself (OpenID Connect Core 3.1.3.7), so it doesn't trust
  that Keycloak did what it asked.
- The page keeps the payment in sessionStorage during the login, so the customer only presses Betal again.
  It gets a new `Idempotency-Key`, which is safe because the refused payment was never made.
- The customer can set their own limit below the bank's (`PUT /payment-limit`), stored per customer in
  `payment_limit`. Lowering it needs nothing extra. Raising it is the first thing someone at an open
  session would try, so it needs the same recent login as a large payment. If the bank later lowers its
  limit, the lower of the two applies.

## Consequences

- The fintech client gets the same 401 and has to send its user through a new login. The e2e fintech flow
  only pays small amounts, so it is not affected yet.
- The rule only looks at single payments. Many payments just under the limit are not caught; a daily
  limit would be the next step.
- A fintech client with the `payments` scope can also change the customer's limit. Lowering it does no
  harm, and raising it needs a fresh login by the customer, so this is left as it is for now.
- Refreshing a token keeps the old `auth_time`, so a refresh token can't be used to get around it.
