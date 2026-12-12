# ADR 0022: Customers' names and saved payees are encrypted with OpenBao's transit engine

Status: Accepted

## Context

account-service's database holds what customers type themselves: the names of their accounts, and the payees
they save, with a name and an account number. Postgres encrypts nothing by itself. A backup, a copy of the volume,
or someone who can read the tables sees all of it. ADR 0021 lets support see some of a customer's data, which
made it worth asking who else can.

## Decision

The account name, the payee's name and the payee's account number are encrypted in account-service before they go
into Postgres, with OpenBao's transit engine and the key `account-pii`. The key never leaves OpenBao. The service
sends the text and gets `vault:v1:...` back, and the other way when it reads. Only account-service's OpenBao
policy may use the key, and only to encrypt and decrypt: it can't read, export, rotate or delete it.

The key is derived per customer, with the customer's id as context. A value can only be decrypted with the same
customer's id, so a row copied to another customer can't be read there. It is also convergent: the same value for
the same customer gives the same ciphertext. That keeps the database's "one payee per account number" rule
working without the database seeing the number.

The database can no longer sort by the name, so the service sorts after decrypting. Rows stored before this are
encrypted when the service starts. Without OpenBao, when the service runs by hand, nothing is encrypted.

The account's own number stays plain. It is how payments and the ledger find the account, and it is not secret
in the same way: it is on every payment the customer sends.

## Alternatives

- Disk or volume encryption. Protects a stolen disk, not someone who can read the tables or a backup.
- Postgres `pgcrypto` with a key in the service. The key would be in the service's memory and config, and the
  SQL with the key in it could end up in logs.
- A key in the service from OpenBao's kv store, encrypting in the service. Fewer calls, but the key would be
  in every copy of the service and in its memory, which is what transit avoids.
- Encrypting every column. The balance and the account number are needed by the database for checks and
  lookups, so they would need another approach, like a blind index.

## Consequences

- Reading accounts or payees is one more call, to OpenBao. It is a batch per request, not per row.
- If OpenBao is down, account-service can't read names. Payments still work, since they don't use names.
- Convergent encryption shows when two of the same customer's rows have the same value. That is why the context is
  the customer: the same value for two customers gives two different ciphertexts.
- Rotating the key means rewrapping the rows with transit's `rewrap`, which isn't built yet.
