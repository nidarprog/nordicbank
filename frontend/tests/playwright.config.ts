import { defineConfig, devices } from '@playwright/test'

// Runs in its own container against the real stack. start.sh forwards localhost:3000 and localhost:8443 to the
// web container and Keycloak, so the browser uses the same addresses as on the host and the redirects and cookies
// work as they do there. The tests share Kari's and Ola's accounts, so they run one at a time.
export default defineConfig({
  testDir: './tests',
  globalSetup: './warm-up.ts',
  workers: 1,
  fullyParallel: false,
  retries: 0,
  timeout: 60_000,
  expect: { timeout: 15_000 },
  reporter: [['list']],
  outputDir: '/tmp/test-results',
  use: {
    baseURL: 'https://localhost:3000',
    locale: 'nb-NO',
    trace: 'retain-on-failure',
  },
  projects: [
    { name: 'desktop', use: { ...devices['Desktop Chrome'] }, testIgnore: /phone/ },
    { name: 'phone', use: { ...devices['Pixel 7'] }, testMatch: /phone/ },
  ],
})
