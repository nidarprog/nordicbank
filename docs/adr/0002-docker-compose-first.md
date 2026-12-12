# ADR 0002: Docker Compose as the primary way to run the platform

Status: Accepted

## Context

Anyone evaluating the project should be able to run all of it without installing Java, Node.js, Kafka,
PostgreSQL or Keycloak, and without manual configuration.

## Decision

`docker compose up --build -d --wait` is the supported way to run the platform, from the first commit.

- Services are built inside Docker by a shared multi-stage Dockerfile, so no local JDK is needed.
- Every container has a health check, and dependents wait on `service_healthy`, so `--wait` only returns
  when the platform actually works.
- Bootstrap is automatic: database users, Flyway migrations, Kafka topics, Keycloak realm and demo users.
- CI runs the same command and an end-to-end smoke test on every push.

## Consequences

- Each new service must add a health check and its bootstrap to Compose before it is considered done.
- Memory is the main constraint; the target is the platform running in about 10 GB.
- Kubernetes manifests come later and reuse the same images.
