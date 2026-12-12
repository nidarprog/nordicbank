#!/usr/bin/env bash
# Runs ./gradlew build in a container: compiles everything, runs the unit and Testcontainers tests, detekt and
# ktlint. Works on a copy, so nothing is written to the repo on the host, and the host needs no Java.
set -euo pipefail

# A clean copy every start, since "docker compose run tests" starts the same container again.
rm -rf /work
mkdir -p /work
tar -C /src --exclude=./.git --exclude='*/build' --exclude=./.gradle --exclude='*/node_modules' -cf - . \
    | tar -C /work -xf -
cd /work
chmod +x gradlew
# Two workers at a time. The whole stack is running next to it, and with more the Testcontainers tests time out
# waiting for their own Postgres, Kafka and Redis. GRADLE_WORKERS changes it.
exec ./gradlew build --no-daemon --console=plain --max-workers="${GRADLE_WORKERS:-2}"
