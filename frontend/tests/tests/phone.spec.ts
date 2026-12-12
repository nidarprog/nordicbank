import { expect, test } from '@playwright/test'
import { logIn, openTab } from './helpers'

test('on a phone the history is one block per payment, with the column name before each value', async ({ page }) => {
  await logIn(page, 'kari.nordmann')
  await openTab(page, 'Historikk')
  const firstRow = page.locator('tbody tr').first()
  await expect(firstRow).toBeVisible()
  await expect(page.locator('thead')).toBeHidden()
  const label = await firstRow
    .locator('td')
    .first()
    .evaluate((cell) => getComputedStyle(cell, '::before').content)
  expect(label).toBe('"Tidspunkt"')
})
