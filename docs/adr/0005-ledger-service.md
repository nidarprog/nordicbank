# ADR 0005: A separate ledger with double-entry bookkeeping

Status: Accepted

## Context

account-service keeps one balance column per account and updates it in place. That is fast and easy to
lock, but it doesn't say how a balance came to be, and a bug or a bad update leaves no trace.

Banks keep a ledger next to that: every movement written down as debits and credits that always add up to
zero, never changed afterwards. It should be possible to check the balances in account-service against it.

## Decision

A new ledger-service with its own database reads `PaymentCompleted` events from Kafka and books each one as
a journal entry with two postings: minus the amount on the debit account, plus the amount on the credit
account.

The database enforces the rules, not only the Kotlin code:

- A deferred constraint trigger checks at commit that every entry has at least two postings, that they sum
  to zero per currency, and that each posting has the same currency as its account.
- Triggers refuse `UPDATE`, `DELETE` and `TRUNCATE` on entries and postings. A mistake is fixed with a new
  entry, not by editing an old one.
- `journal_entry.event_id` is unique. A redelivered event is inserted with `ON CONFLICT DO NOTHING` and
  changes nothing.

Balances are not stored in the ledger. They are the sum of an account's postings.

The consumer commits Kafka offsets by hand after the database commit. If booking fails it goes back to the
last committed offset and tries again, so an event is never skipped. Events that can't be read are logged
and skipped, since retrying them would block the partition forever.

The demo accounts get their starting balances from one opening entry against an internal "Opening
balances" account, so the ledger starts out matching account-service.

## Alternatives

- Ledger tables inside account-service, written in the payment transaction. Always in step, but it is the
  same database and the same code, so it can't catch mistakes in either.
- Storing a running balance per ledger account. Faster to read, but it's one more number that can go
  wrong. Summing is fine at this size; snapshots can come later.
- Kafka's exactly-once (transactional consumer). Only helps when the output also goes to Kafka. Here the
  output is Postgres, so the unique event id does the job.

## Consequences

- The ledger runs a little behind account-service. The e2e checks wait for the consumer group to catch up
  before comparing balances.
- Accounts that the ledger hasn't seen are created from the event, so the event carries IBAN, owner and
  currency for both sides.
- A broken event is skipped and only shows up in the log. Replaced by a dead letter topic, see ADR 0008.
- Account opening isn't an event yet. New accounts with money in them would need an opening entry.
