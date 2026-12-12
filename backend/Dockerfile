# syntax=docker/dockerfile:1.7
# Shared by all Kotlin apps: the services and the tools. MODULE is the project directory, e.g.
# services/account-service. The build context is backend/.

FROM eclipse-temurin:21-jdk-noble@sha256:43151467884a80872f6b3683c08969a8d07188ce3d0c357da52bb7e931c350c1 AS build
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

FROM eclipse-temurin:21-jre-noble@sha256:d8c4be3c3bfbb003cf84ce7ad32dd73533cee8f21bd8a0a1f9a38eaddcdfd443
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
