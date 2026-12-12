# ADR 0011: Redis users and ACLs

Status: Accepted. The users log in with certificates instead of passwords since [ADR 0013](0013-client-certificates-and-postgres-tls.md).

## Context

Redis had no login. Anything on the Docker network, or on port 6379 from the host, could run any command.
Two things in there matter:

- `dpop:jti:*`, the keys account-service and the ledger use to see that a DPoP proof is only used once.
  Deleting one lets a captured proof be sent again within its 60 seconds.
- `portal:*`, the portal's logins in progress and its sessions. The tokens in them can't be used without
  the portal's keys (T39), but anyone could delete them and log customers out, or read who is logged in.

## Decision

Every service logs in to Redis as its own user, and the default user is off.

- `infra/redis/start.sh` writes the users into Redis's config from passwords in the environment and starts
  Redis. The passwords come from `.env`, with development defaults in `compose.yaml`, like the others.
- `account-service` and `ledger-service` may only run `SET` and `PING`, and only on `dpop:jti:*`. They
  can't read or delete the keys, only add new ones.
- `customer-portal` may run `SET`, `GETEX`, `GETDEL`, `DEL` and `PING` on `portal:*`.
- A client that doesn't log in gets `NOAUTH` for everything. The health check uses that to see that Redis
  is up, since it has no user.
- The services read `REDIS_USERNAME` and `REDIS_PASSWORD` through `RedisConnection` in `libs/ktor-security`,
  so the password isn't part of the URL and stays out of logs.
- The Testcontainers tests start Redis with the same `start.sh`, so a command a service needs but its ACL
  doesn't allow fails in the tests and not first in the running stack.

## Alternatives

- `requirepass` only. One password for everyone stops outsiders, but any service could still touch the
  others' keys.
- An ACL file mounted into the container. Then the passwords, or their hashes, live in a file in the
  repository instead of in `.env`.
- A Redis per service. Cleaner separation, but three more containers for what is two small key spaces.

## Consequences

- account-service and the ledger share `dpop:jti:*`. A proof is bound to one method and URL, so a proof for
  one service is never valid at the other, and neither of them can delete keys.
- Redis sends `AUTH` in plain text. The connection still has no TLS, so someone who can listen on the Docker
  network can see the passwords. [ADR 0012](0012-tls-to-kafka-and-redis.md) adds TLS.
- A new command in a service needs a change to its line in `start.sh`, and the tests will say so.
