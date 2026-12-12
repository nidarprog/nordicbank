# syntax=docker/dockerfile:1.7
# Playwright tests of the customer portal in a real browser. The image has the browsers for this exact
# Playwright version, so @playwright/test in package.json must stay the same version.
FROM mcr.microsoft.com/playwright:v1.66.0-noble@sha256:34fd38488e4367bb217f88795119f8f07eb2822ee8684d7f24d3430945319bbe
# certutil to trust the local CA in Chromium, socat to reach the stack on the host's addresses.
RUN apt-get update \
    && apt-get install -y --no-install-recommends libnss3-tools socat \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /tests
COPY package.json package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --ignore-scripts --no-audit --no-fund
COPY playwright.config.ts warm-up.ts start.sh ./
COPY tests tests
# No npm update notice in the test output.
ENV NPM_CONFIG_UPDATE_NOTIFIER=false
USER pwuser
ENTRYPOINT ["sh", "/tests/start.sh"]
