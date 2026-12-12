import { expect, type Page } from '@playwright/test'

export const KARI_CHECKING = 'NO0300000000011'
export const KARI_SAVINGS = 'NO0300000000022'
export const OLA_CHECKING = 'NO0300000000033'

// The test users' passwords are in .env, the same place Keycloak gets them from when it imports the realm.
const passwordVariables: Record<string, string> = {
  'kari.nordmann': 'KARI_PASSWORD',
  'ola.nordmann': 'OLA_PASSWORD',
}

function passwordFor(username: string): string {
  const variable = passwordVariables[username]
  const password = variable ? process.env[variable] : undefined
  if (!password) throw new Error(`no password for ${username}, is ${variable} set?`)
  return password
}

// Logs in the way a customer does: the portal's button, Keycloak's form, and back to the portal.
export async function logIn(page: Page, username: string) {
  await page.goto('/')
  await page.getByRole('link', { name: 'Logg inn' }).click()
  await page.locator('#username').fill(username)
  await page.locator('#password').fill(passwordFor(username))
  await page.locator('#kc-login').click()
  await expect(page.getByRole('button', { name: 'Logg ut' })).toBeVisible()
}

export async function openTab(page: Page, name: string) {
  await page.getByRole('navigation').getByRole('link', { name, exact: true }).click()
}

// Something to find the payment by afterwards.
export const marker = (what: string) => `${what} ${Date.now().toString(36)}`
