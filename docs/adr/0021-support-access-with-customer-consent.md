# ADR 0021: Customer support sees a customer's data only after the customer says yes

Status: Accepted

## Context

Customer support needs to look at a customer's accounts and payments to help when the customer calls. Until now
nobody at the bank could do that through the services: every read was tied to the customer's own `sub`. The
usual shortcut is a support role that can read everything. That gives every support employee every customer's
data all the time, and a stolen support login gives it to anyone. GDPR asks for the least access needed, and
the customer can't see who looked.

The bank also needs someone who can check afterwards what support did, without being able to do it themselves.

## Decision

Two roles for staff in Keycloak, `support` and `auditor`, given to people, not to customers. Staff log in to their
own app, the support app on https://localhost:3003, through their own Keycloak client `support-portal`. The
support app is the portal backend again, run with `PORTAL_STAFF=true`: same code for login, sessions and DPoP,
but its own client, its own keys, its own Redis keys and cookie names, and only the staff's pages.

Staff log in with a password and a one-time code (TOTP). The client asks for `acr` level 2, and the realm's flow
only gives that after the code. account-service checks `acr` is `mfa` on every staff call, and that the token came
through `support-portal`. A customer token, a token from another app, or a staff token without the code gets 403.

Support can't read anything by having the role. They ask for access with the account number the customer
gives them, a case number and a reason. account-service stores the request in `support_access`. The customer
sees it in the bank's own app with the staff member's name, the case and the reason, and has 10 minutes to say
yes or no. A yes needs a fresh login, like a large payment. Access then lasts 30 minutes, and either side can end
it earlier.

While it lasts, support can only read: the customer's accounts with the account numbers cut to the last four
digits, and their payments without messages and with the other account cut down too. They can't pay, change
limits or see payees. Unknown account numbers and the staff member's own account get the same answer, so support
can't find out which numbers exist by asking.

Every step is in the audit log (ADR 0017), in the same transaction as the change: asked, refused, granted,
denied, ended, and each page support opened. Each entry names the customer, so the customer sees it in
"Aktivitet", and so does a read that was refused.

The auditor reads the whole audit log through `GET /audit`, newest first, or only what is about one person, and
can check the chain with `GET /audit/check`. They see the hashes so they can check them on their own. They can't
ask for access to customers, and each read of the log is logged as well.

## Alternatives

- A support role that reads everything, and an audit log afterwards. Simple, and common, but the log only tells
  you after the fact, and the customer has no say.
- Keycloak's impersonation. Support would act as the customer, with every right the customer has, including
  payments. Far too much, and the audit log would show the customer as the one who did it.
- The customer gives support a one-time code on the phone. Works without the app, but codes said out loud end up
  written down, and the customer can't see or end the access afterwards.
- A separate support service with its own database. A cleaner split, but it would need its own copy of the
  accounts or a way into account-service's, which is the access this is meant to limit.

## Consequences

- Support can't help a customer who can't log in to the bank. That needs another way in, like a check of the
  customer's identity on the phone and a supervisor's approval, which isn't built.
- There is no support lead role that can see other employees' requests. The auditor sees them in the log.
- The staff's one-time code secrets are in OpenBao (`secret/test-users`) and in the realm import, so a fresh
  Keycloak gets them. A real bank would have staff enrol their own authenticator, or use a hardware key.
- Kafka's copy of the audit log now also holds which staff member looked at which customer.
