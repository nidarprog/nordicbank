# ADR 0017: Audit log with a hash chain

Status: Accepted

## Context

A bank has to be able to say afterwards who did what: which customer made a payment, through which app, and
what was refused and why. The application logs had some of it, but logs roll over, are spread across
containers, and anyone who can write to them can change them. Nothing recorded refused payments, logins that
were too old for a payment, or the ledger reading every customer's balance.

## Decision

account-service writes an `audit_event` row for:

- every payment, made or refused, with the amount, the accounts and the reason
- a payment or a higher limit that needs a new login first
- every change of the payment limit, with the limit before and after, and one that was refused
- every time the ledger reads all balances

Each row has who (`sub`), which client (`azp`), the request id, when, and what came of it. A replayed payment is
the same payment answered again, so it gets no new row.

The rows that come with a change, a payment or a new limit, are written in the same transaction as the
change. A payment can't happen without its row, and a row can't exist for a payment that was rolled back.

The rows form a hash chain. Each row's hash covers its own fields and the hash of the row before it. An
advisory lock makes sure only one row is added at a time. Changing, deleting or reordering a row breaks every
hash after it. `/health/audit` walks the chain and says whether it holds.

The database refuses `UPDATE`, `DELETE` and `TRUNCATE` on the table. But account-service owns its database
and could drop that trigger, and could write a whole new chain. So every row also goes to Kafka through the
outbox, to `audit.audit-events.v1`, which has one partition, is kept forever, and only account-service may
write to. A rewritten chain in the database would no longer match the copy. e2e reads the copy and checks
every hash on its own, without the database.

Customers see their own entries on `/activity`, but only through the bank's own app. A fintech that may read
the accounts shouldn't see what the customer did elsewhere.

## Alternatives

- Only application logs, shipped somewhere central. Easy, but they are text, they are not tied to the
  transaction, and they can be changed or lost on the way.
- A separate audit service that the others call. A cleaner split, but a payment would depend on one more
  service being up, and the row would no longer be in the same transaction.
- A write-once store like S3 with object lock. That is where the copy would go in a real setup. Kafka with
  infinite retention and a single writer is the closest thing in this stack.
- Signing each row with a key instead of chaining. A signature proves who wrote a row, not that none are
  missing, so it would still need the chain.

## Consequences

- Every audited change waits for the same lock. Fine at this scale, but a bank with many payments a second
  would chain per shard or per day and link those together.
- `/health/audit` reads the whole table every time. With millions of rows it would check from the last
  checked row instead.
- The copy on Kafka has the same fields as the table, so it holds account numbers and amounts. Only
  account-service, e2e and Kafka UI may read it.
- A row that can't be written stops the payment. That is on purpose: an unaudited payment is worse than a
  failed one.
