# syntax=docker/dockerfile:1.7
# Shared by all Kotlin apps: the services and the tools. MODULE is the project directory, e.g.
# services/account-service. The build context is backend/.

FROM eclipse-temurin:25-jdk-noble@sha256:e1a6ad3d4280bd8c0e501c240b51c85534caf2322a2ae9156fc64ed263f3892f AS build
WORKDIR /workspace
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY config config
COPY libs libs
COPY services services
COPY tools tools
ARG MODULE
# Locked: Compose builds several images at once, and Gradle can't share its cache between containers.
RUN --mount=type=cache,target=/root/.gradle,sharing=locked \
    chmod +x gradlew && ./gradlew --no-daemon --console=plain ":$(echo "$MODULE" | tr / :):installDist"

FROM eclipse-temurin:25-jre-noble@sha256:22979b66470fe2b26bfe2716793388ddcc131cc6965772f1d0383c8154138fdd
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system app && useradd --system --gid app --no-create-home app
ARG MODULE
COPY --from=build /workspace/${MODULE}/build/install/service /app
USER app
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
EXPOSE 8443
COPY start-service.sh /app/start-service.sh
ENTRYPOINT ["sh", "/app/start-service.sh"]
