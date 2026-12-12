# ADR 0008: Dead letter topic for the ledger

Status: Accepted

## Context

ledger-service had two ways to handle an event it couldn't book (see ADR 0005):

- An event that couldn't be read was logged and skipped. Its offset was committed, so it was gone. The
  payment stayed in account-service but never reached the ledger, and the only trace was a log line.
- Any error from the database made the consumer go back and try the batch again, without end. That is
  right when Postgres is down. But if the database refuses one event for good, every event behind it on
  that partition waits forever.

## Decision

Events that can't be booked go to `payments.payment-events.v1.dlt`.

- The event goes as it came, with its key and headers, plus `dlt-original-topic`,
  `dlt-original-partition`, `dlt-original-offset`, `dlt-reason` and `dlt-failed-at`.
- A broken event (bad JSON, missing fields, zero or negative amount, same account on both sides) goes
  there straight away.
- Database errors are sorted by SQLState. Classes 22 (bad data), 23 (broken constraint) and P0 (the
  ledger's own triggers) won't change by trying again. The event is tried a few times, then goes to the
  dead letter topic. Everything else, like a lost connection or a deadlock, is tried again until it works,
  as before.
- The producer uses `acks=all` and idempotence, and waits for the answer. The offset of the event is
  committed right after, so it is neither lost nor sent twice when the rest of the batch is retried.
- Event types the ledger doesn't know are still skipped. They are for someone else, or newer than the code.

## Alternatives

- A retry topic with delays before the dead letter topic. Good for errors that pass after minutes, but
  those are the ones we already retry in place. It adds a topic and a consumer for little gain here.
- A table in the ledger database for failed events. Easy to query, but it doesn't work when the database is
  the problem, and it mixes broken input with the books.
- Stopping the consumer on the first bad event. Safe, but one bad event stops all bookings.

## Consequences

- Nothing that comes in is lost without a trace. The dead letter topic has to be watched. For now that is
  Kafka UI on port 8090, or `docker compose run --rm dlt-replay list`.
- `dlt-replay replay <partition>:<offset>` sends one event back after a fix, with its key and headers and a
  `replayed-from` header. It only sends to the topic the dead letter topic belongs to, whatever the event's
  headers say. The ledger books an event once, so sending one back twice does no harm. There is no way to
  edit an event before sending it back, on purpose: a changed payment should come from account-service.
- Unknown SQLStates count as passing. A new kind of permanent error would block the partition until the list
  is updated, which is the safer way to be wrong.
