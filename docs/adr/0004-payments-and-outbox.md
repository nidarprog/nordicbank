# ADR 0004: Payments in account-service, events through an outbox

Status: Accepted

## Context

A payment between two accounts in the bank has to take money from one balance and add it to another,
record the payment, and tell the rest of the platform (the ledger, later notifications) that it happened.
Balances live in account-service's database.

Two things must never happen: money taken or added twice, and a payment that is committed but never
announced (or announced but never committed).

## Decision

Payments are made in account-service, not in a separate payment service. One database transaction:

1. takes a lock on the Idempotency-Key, and returns the earlier result if the key was used before,
2. locks both account rows in id order,
3. checks ownership, currency and balance,
4. updates both balances, inserts the payment row and inserts a `PaymentCompleted` row in `outbox`.

A background job in the same service reads unpublished outbox rows in order, sends them to Kafka and
marks them as published.

## Alternatives

- A separate payment-service calling account-service to debit and credit. That needs a saga with
  compensation for something one local transaction does correctly. Worth it when payments to other
  banks arrive, not before.
- Writing to Kafka directly after the commit. If the service dies between commit and send, the event is
  lost. Sending before the commit can announce a payment that then rolls back.
- Kafka transactions together with the database. Kafka and Postgres can't share one transaction.

## Consequences

- Delivery is at least once. Consumers must deduplicate on the `event-id` header.
- Payments keep working while Kafka is down; events wait in the outbox and go out when it is back.
- With several instances, one sends at a time: the publisher takes a Postgres advisory lock for each batch,
  and the others try again on their next round. Sharing the work with `FOR UPDATE SKIP LOCKED` was the first
  idea, but then two instances can send their batches out of order, and the audit chain's copy on Kafka
  came out of order the first time account-service ran as two copies on Kubernetes. One sender is plenty at
  this volume.
- Rejected payments are not stored, so a retry after a rejection is checked again. Rejections change
  nothing, so that is safe.
