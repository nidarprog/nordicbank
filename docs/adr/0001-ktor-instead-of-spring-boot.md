# ADR 0001: Ktor instead of Spring Boot

Status: Accepted

## Context

The platform's services are written in Kotlin. The two realistic choices were Spring Boot and Ktor.
Spring Boot has broader enterprise adoption and Spring Security supports more OAuth features out of the box.
Ktor is Kotlin-native, coroutine-first and explicit: nothing is configured unless the code says so.

## Decision

Use Ktor 3 for all services.

## Consequences

- Security behaviour is explicit and reviewable in one place (`libs/ktor-security`) instead of auto-configured.
- FAPI 2.0 resource-server features such as DPoP proof validation are not provided by Ktor and must be built
  on established libraries (Nimbus JOSE + JWT, auth0 java-jwt). No custom cryptography.
- More wiring code per service. Dependency injection is done by hand while services are small;
  a container (Koin) is added only when wiring becomes hard to follow.
