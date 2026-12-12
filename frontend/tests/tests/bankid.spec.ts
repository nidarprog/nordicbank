import { expect, test } from '@playwright/test'
import { KARI_CHECKING, OLA_CHECKING } from './helpers'

// Kari's test person in the BankID simulator, linked to her customer in the realm file.
const KARI_NNIN = '14838540296'

test('kari logs in with BankID instead of a password and sees her accounts', async ({ page }) => {
  const password = process.env.BANKID_TEST_PASSWORD
  if (!password) throw new Error('BANKID_TEST_PASSWORD is not set')
  await page.goto('/')
  await page.getByRole('link', { name: 'Logg inn' }).click()
  await page.getByRole('link', { name: 'BankID' }).click()
  await expect(page).toHaveURL(/\/realms\/bankid-sim\//)
  await page.locator('#username').fill(KARI_NNIN)
  await page.locator('#password').fill(password)
  await page.locator('#kc-login').click()
  await expect(page.getByRole('button', { name: 'Logg ut' })).toBeVisible()
  await expect(page.getByText(KARI_CHECKING)).toBeVisible()
  await expect(page.getByText(OLA_CHECKING)).toHaveCount(0)
})
