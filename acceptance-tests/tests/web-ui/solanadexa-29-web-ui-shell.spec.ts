import { expect, Page, test } from '@playwright/test'
import { readdirSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, run, tail } from '../gradle-build/gradle-build'
import { freePort, RunningProcess, WebUiService } from './web-ui-service'

// SOLANADEXA-29 — Web UI shell served by the backend (architecture.md 9.1, PD-28).
// The jar is built with `./gradlew :app:bootJar` from a clean clone of the commit
// under test and started from the outside with the web server but without the
// indexer (technical-standards.md 10), on port 8080 when it is free so the Vite
// dev server proxy can reach it. The pages are checked in a real Chromium browser.
// Nothing calls mainnet or the owner's database.

const TITLE = 'Solana DEX Aggregator'
const LINKS: [text: string, path: string][] = [
  ['Quote', '/'],
  ['Compare', '/compare'],
  ['Statistics', '/stats'],
]
const PAGES: [path: string, heading: string][] = [
  ['/', 'Quote'],
  ['/compare', 'Jupiter comparison'],
  ['/stats', 'Provider statistics'],
]
const UNKNOWN = ['/no/such/page', '/some/unknown/page']

let service: WebUiService

test.describe.configure({ mode: 'serial' })

test.beforeAll(async () => {
  test.setTimeout(20 * 60 * 1000)
  service = new WebUiService({ preferredPort: 8080 })
  await service.start()
})

test.afterAll(() => service?.stop())

/** Opens an address, and collects browser errors and full page loads from then on. */
async function open(page: Page, path: string): Promise<{ errors: string[]; documentLoads: () => number }> {
  const errors: string[] = []
  let loads = 0
  page.on('pageerror', (error) => errors.push(`pageerror: ${error.message}`))
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(`console: ${message.text()}`)
  })
  page.on('request', (request) => {
    if (request.resourceType() === 'document') loads += 1
  })
  const response = await page.goto(`${service.baseUrl}${path}`)
  expect(response?.status()).toBe(200)
  return { errors, documentLoads: () => loads }
}

async function expectLinkBar(page: Page): Promise<void> {
  const links = page.getByRole('navigation').getByRole('link')
  await expect(links).toHaveText(LINKS.map(([text]) => text))
  for (const [index, [, path]] of LINKS.entries()) {
    await expect(links.nth(index)).toHaveAttribute('href', path)
  }
}

async function expectOnlyHeading(page: Page, heading: string): Promise<void> {
  const headings = page.getByRole('heading')
  await expect(headings).toHaveText([heading])
}

test.describe('SOLANADEXA-29 web UI shell from the outside', () => {
  test('Q-029-1 technical AC 7: the jar built with bootJar serves / as the web UI', async ({ request }) => {
    const response = await request.get(`${service.baseUrl}/`)
    expect(response.status()).toBe(200)
    expect(response.headers()['content-type']).toMatch(/^text\/html/)
    const html = await response.text()
    expect(html).toContain(`<title>${TITLE}</title>`)
    expect(html).toContain('id="root"')
    const list = run('jar', ['tf', service.jar], service.checkout.dir)
    expect(list.code).toBe(0)
    expect(list.output).toContain('BOOT-INF/classes/static/index.html')
  })

  PAGES.forEach(([path, heading], index) => {
    test(`Q-029-${index + 2} technical ACs 2, 3, 4: ${path} shows the link bar, the heading "${heading}", and the tab title`, async ({ page }) => {
      const { errors } = await open(page, path)
      await expectLinkBar(page)
      await expectOnlyHeading(page, heading)
      await expect(page).toHaveTitle(TITLE)
      expect(new URL(page.url()).pathname).toBe(path)
      expect(errors).toEqual([])
    })
  })

  test('Q-029-5 technical AC 2: clicking each link shows its page heading with no page reload', async ({ page }) => {
    const { errors, documentLoads } = await open(page, '/')
    await page.evaluate(() => ((window as unknown as { qaMarker: string }).qaMarker = 'qa-029'))
    const order: [link: string, path: string, heading: string][] = [
      ['Compare', '/compare', 'Jupiter comparison'],
      ['Statistics', '/stats', 'Provider statistics'],
      ['Quote', '/', 'Quote'],
      ['Statistics', '/stats', 'Provider statistics'],
      ['Compare', '/compare', 'Jupiter comparison'],
    ]
    for (const [link, path, heading] of order) {
      await page.getByRole('navigation').getByRole('link', { name: link, exact: true }).click()
      await expect(page).toHaveURL(`${service.baseUrl}${path}`)
      await expectOnlyHeading(page, heading)
      await expectLinkBar(page)
      await expect(page).toHaveTitle(TITLE)
    }
    expect(await page.evaluate(() => (window as unknown as { qaMarker?: string }).qaMarker)).toBe('qa-029')
    expect(documentLoads()).toBe(1)
    expect(errors).toEqual([])
  })

  test('Q-029-6 technical-standards.md 12 (popstate): the browser Back and Forward buttons show the earlier page with no reload', async ({ page }) => {
    const { errors, documentLoads } = await open(page, '/')
    await page.getByRole('navigation').getByRole('link', { name: 'Compare', exact: true }).click()
    await expectOnlyHeading(page, 'Jupiter comparison')
    await page.getByRole('navigation').getByRole('link', { name: 'Statistics', exact: true }).click()
    await expectOnlyHeading(page, 'Provider statistics')
    await page.goBack()
    await expect(page).toHaveURL(`${service.baseUrl}/compare`)
    await expectOnlyHeading(page, 'Jupiter comparison')
    await page.goBack()
    await expect(page).toHaveURL(`${service.baseUrl}/`)
    await expectOnlyHeading(page, 'Quote')
    await page.goForward()
    await expect(page).toHaveURL(`${service.baseUrl}/compare`)
    await expectOnlyHeading(page, 'Jupiter comparison')
    expect(documentLoads()).toBe(1)
    expect(errors).toEqual([])
  })

  UNKNOWN.forEach((path, index) => {
    test(`Q-029-${index + 7} technical AC 3: unknown address ${path} shows only the link bar and "Page not found", with the address unchanged`, async ({ page }) => {
      const { errors } = await open(page, path)
      await expectLinkBar(page)
      await expectOnlyHeading(page, 'Page not found')
      await expect(page).toHaveTitle(TITLE)
      expect(page.url()).toBe(`${service.baseUrl}${path}`)
      expect(errors).toEqual([])
    })
  })

  test('Q-029-9 technical AC 3: a link click from the not-found page goes to the right page', async ({ page }) => {
    const { errors, documentLoads } = await open(page, '/no/such/page')
    await page.getByRole('navigation').getByRole('link', { name: 'Statistics', exact: true }).click()
    await expect(page).toHaveURL(`${service.baseUrl}/stats`)
    await expectOnlyHeading(page, 'Provider statistics')
    expect(documentLoads()).toBe(1)
    expect(errors).toEqual([])
  })

  test('Q-029-10 technical AC 6: /stats and /some/unknown/page give index.html over HTTP', async ({ request }) => {
    const index = await (await request.get(`${service.baseUrl}/`)).text()
    for (const path of ['/stats', '/compare', '/some/unknown/page']) {
      const response = await request.get(`${service.baseUrl}${path}`)
      expect(response.status(), path).toBe(200)
      expect(response.headers()['content-type'], path).toMatch(/^text\/html/)
      expect(await response.text(), path).toBe(index)
    }
  })

  test('Q-029-11 technical AC 6: /api/unknown gives HTTP 404, not index.html', async ({ request }) => {
    for (const path of ['/api/unknown', '/api/v1/unknown/path']) {
      const response = await request.get(`${service.baseUrl}${path}`)
      expect(response.status(), path).toBe(404)
      const text = await response.text()
      expect(text, path).not.toContain('<title>')
      expect(text, path).not.toContain('id="root"')
      expect(text, path).not.toMatch(/Exception|\bat [\w.$]+\(/)
    }
  })

  test('Q-029-12 technical AC 1: npm test and npm run lint pass in web/ of a clean checkout', () => {
    const web = join(service.checkout.dir, 'web')
    const unit = run('npm', ['test'], web)
    expect(unit.code, tail(unit.output)).toBe(0)
    const lint = run('npm', ['run', 'lint'], web)
    expect(lint.code, tail(lint.output)).toBe(0)
  })

  test('Q-029-13 What to Build (Vite proxy): the dev server answers /api like localhost:8080 does', async ({ request }) => {
    const port = await freePort()
    const web = join(service.checkout.dir, 'web')
    const vite = new RunningProcess('npx', ['vite', '--port', String(port), '--strictPort', '--host', '127.0.0.1'], web)
    try {
      await vite.waitFor(() => vite.output().replace(/\x1b\[[0-9;]*m/g, '').includes(`127.0.0.1:${port}/`), 60_000, 'the Vite dev server did not start')
      const path = '/api/v1/tokens?query=USDC'
      const direct = await request.get(`http://localhost:8080${path}`)
      const proxied = await request.get(`http://127.0.0.1:${port}${path}`)
      expect(proxied.status()).toBe(direct.status())
      expect(proxied.headers()['content-type']).toBe(direct.headers()['content-type'])
      expect(normalized(await proxied.text())).toEqual(normalized(await direct.text()))
      const page = await request.get(`http://127.0.0.1:${port}/`)
      expect(await page.text()).toContain(`<title>${TITLE}</title>`)
    } finally {
      vite.stop()
    }
  })
})

/** The body, without a time stamp that changes between two requests. */
function normalized(text: string): unknown {
  try {
    const body = JSON.parse(text) as Record<string, unknown>
    delete body.timestamp
    return body
  } catch {
    return text
  }
}

test.describe('SOLANADEXA-29 build switch', () => {
  test('Q-029-14 technical-standards.md 11: bootJar with -PskipWeb builds a jar without the web UI', () => {
    test.setTimeout(20 * 60 * 1000)
    const checkout = new CleanCheckout()
    try {
      const build = checkout.gradle(':app:bootJar', '-PskipWeb')
      expect(build.code, tail(build.output)).toBe(0)
      expect(readdirSync(join(checkout.dir, 'web'))).not.toContain('node_modules')
      const libs = join(checkout.dir, 'app', 'build', 'libs')
      const jarName = readdirSync(libs).find((name) => name.endsWith('.jar') && !name.endsWith('-plain.jar'))
      expect(jarName).toBeDefined()
      const list = run('jar', ['tf', join(libs, jarName!)], checkout.dir)
      expect(list.code).toBe(0)
      expect(list.output).not.toContain('BOOT-INF/classes/static/index.html')
    } finally {
      checkout.remove()
    }
  })
})
