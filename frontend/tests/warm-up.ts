import { chromium, type FullConfig } from '@playwright/test'
import { logIn } from './tests/helpers'

// Right after the stack starts, Keycloak is slow to answer the first few calls, and the portal gives up on them.
// One login that is allowed to fail a few times gets it going, so the first tests don't fail for that.
export default async function warmUp(config: FullConfig) {
  const baseURL = config.projects[0].use.baseURL
  const browser = await chromium.launch()
  try {
    for (let attempt = 1; ; attempt++) {
      const page = await browser.newPage({ baseURL })
      try {
        await logIn(page, 'kari.nordmann')
        await page.getByRole('button', { name: 'Logg ut' }).click()
        return
      } catch (error) {
        if (attempt === 5) throw error
        console.log(`warm-up login ${attempt} failed, trying again`)
      } finally {
        await page.close()
      }
    }
  } finally {
    await browser.close()
  }
}
