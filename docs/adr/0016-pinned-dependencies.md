# ADR 0016: Pin every dependency to what was tested

Status: Accepted

## Context

The Gradle distribution was pinned by SHA-256 and the versions were in the version catalog, but a version
number only says which release to fetch, not that the file is the one that was fetched before. Docker image
tags can be moved to a new image at any time, `21-jdk-noble` does it with every Java patch. GitHub Actions
were used by tag (`@v7`), which the action's owner can also move. And `npm ci` ran the install scripts of
every package in the portal's lockfile.

Any of these lets someone who takes over a package, an image or an action run code in the build, in CI with
its token, or in the images that end up running.

## Decision

- Gradle checks the SHA-256 of every jar and plugin against `gradle/verification-metadata.xml`. A file that
  doesn't match stops the build. The file is made with
  `./gradlew --write-verification-metadata sha256 build installDist`.
- Every image in `compose.yaml` and the Dockerfiles is pinned by digest, with the tag kept next to it so it
  is readable. The Testcontainers tests use the same digests, from `TestImages`.
- Every action in the workflow is pinned by commit SHA, with the tag in a comment.
- `npm ci` runs with `--ignore-scripts`. The lockfile already has a hash for every package, and `npm ci`
  checks them.
- Dependabot opens a PR when there is something new for Gradle, npm, the Dockerfiles, compose and the
  actions. CI runs the build and e2e on it before anything moves.

## Alternatives

- Pin by version only. Less to maintain, but it trusts the registry to never change a file.
- PGP signatures in Gradle's verification too. Stronger, but many artifacts aren't signed or the keys are
  hard to get, and checksums cover the case that matters here: something changing after it was tested.
- A private mirror (Artifactory, Nexus) in front of Maven Central, npm and Docker Hub. The usual answer in a
  bank, but it's another server to run.

## Consequences

- Adding or upgrading a dependency needs the verification file written again, otherwise the build fails.
- The verification file is written on Linux. Running Gradle directly on Windows or macOS may need it written
  again there for dependencies with platform specific files.
- `TestImages` has to be moved together with `compose.yaml`. Dependabot only changes the YAML.
- A package that really needs its install script would break the portal build. None does today.
