import { expect, test } from '@playwright/test'
import { KARI_CHECKING, KARI_SAVINGS, OLA_CHECKING, logIn, marker, openTab } from './helpers'

test.beforeEach(async ({ page }) => {
  await logIn(page, 'kari.nordmann')
})

test('kari sees her two accounts, and the ledger agrees with them', async ({ page }) => {
  await expect(page.getByRole('heading', { name: 'Kontoer' })).toBeVisible()
  await expect(page.locator('.card')).toHaveCount(2)
  await expect(page.getByText(KARI_CHECKING)).toBeVisible()
  await expect(page.getByText(KARI_SAVINGS)).toBeVisible()
  await expect(page.getByText('Avvik i hovedboka')).toHaveCount(0)
})

test('a payment made in the portal is the newest in the history, with its message', async ({ page }) => {
  const message = marker('Playwright')
  await openTab(page, 'Betale')
  await page.getByLabel('Til kontonummer').fill(OLA_CHECKING)
  await page.getByLabel('Beløp').fill('1,50')
  await page.getByLabel('Melding').fill(message)
  await page.getByRole('button', { name: 'Betal' }).click()
  await expect(page.getByText('Betalingen er gjort.')).toBeVisible()

  await openTab(page, 'Historikk')
  const newest = page.locator('tbody tr').first()
  await expect(newest).toContainText(message)
  await expect(newest).toContainText('-1,50 NOK')

  await newest.click()
  await expect(page.getByText(message)).toBeVisible()
})

test('a transfer between her own accounts needs no account number', async ({ page }) => {
  await openTab(page, 'Overføre')
  await expect(page.getByLabel('Til kontonummer')).toHaveCount(0)
  await page.getByLabel('Beløp').fill('1')
  await page.getByRole('button', { name: 'Overfør' }).click()
  await expect(page.getByText('Overføringen er gjort.')).toBeVisible()
})

test('a saved payee can be picked when paying, and removed again', async ({ page }) => {
  const name = marker('Ola')
  await openTab(page, 'Mottakere')
  // A run that stopped half way may have left Ola saved.
  const left = page.locator('tbody tr', { hasText: OLA_CHECKING })
  if ((await left.count()) > 0) await left.getByRole('button', { name: 'Slett' }).click()

  await page.getByLabel('Navn').fill(name)
  await page.getByLabel('Kontonummer').fill(OLA_CHECKING)
  await page.getByRole('button', { name: 'Lagre' }).click()
  await expect(page.locator('tbody tr', { hasText: name })).toBeVisible()

  await openTab(page, 'Betale')
  await page.getByLabel('Lagret mottaker').selectOption({ label: `${name} (${OLA_CHECKING})` })
  await expect(page.getByLabel('Til kontonummer')).toHaveValue(OLA_CHECKING)

  await openTab(page, 'Mottakere')
  await page.locator('tbody tr', { hasText: name }).getByRole('button', { name: 'Slett' }).click()
  await expect(page.getByText(`${name} er slettet.`)).toBeVisible()
  await expect(page.locator('tbody tr', { hasText: name })).toHaveCount(0)
})

test('kari is told right away when ola pays her', async ({ page, browser }) => {
  // Ola in a browser of his own, with his own cookies.
  const olas = await browser.newContext()
  const ola = await olas.newPage()
  await logIn(ola, 'ola.nordmann')
  await openTab(ola, 'Betale')
  await ola.getByLabel('Til kontonummer').fill(KARI_CHECKING)
  await ola.getByLabel('Beløp').fill('2,25')
  await ola.getByRole('button', { name: 'Betal' }).click()
  await expect(ola.getByText('Betalingen er gjort.')).toBeVisible()
  await olas.close()

  const notice = page.getByRole('status')
  await expect(notice).toContainText('2,25 NOK')
  await expect(notice).toContainText(OLA_CHECKING)
})

test('the apps tab says which apps outside the bank have access', async ({ page }) => {
  await openTab(page, 'Apper')
  await expect(page.getByRole('heading', { name: 'Apper med tilgang' })).toBeVisible()
  await expect(page.getByText(/Ingen apper utenfor banken|Trekk tilbake/).first()).toBeVisible()
})

test('dark mode is kept after a reload', async ({ page }) => {
  await openTab(page, 'Innstillinger')
  await page.getByLabel('Mørkt').check()
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark')
  await page.reload()
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark')
  await page.getByLabel('Som systemet').check()
  await expect(page.locator('html')).not.toHaveAttribute('data-theme')
})

test('after logging out the portal asks for a login again, also after a reload', async ({ page }) => {
  await page.getByRole('button', { name: 'Logg ut' }).click()
  await expect(page.getByRole('link', { name: 'Logg inn' })).toBeVisible()
  await page.reload()
  await expect(page.getByRole('link', { name: 'Logg inn' })).toBeVisible()
})
