import { expect, Page, Route, test } from '@playwright/test'
import { WebUiService } from './web-ui-service'

// SOLANADEXA-36 — Provider statistics web page (architecture.md 9.4, PD-29,
// SOLANADEXA-16 AC 1, 5, 6, 7, 10, 11, 12).
// The jar is built with `./gradlew :app:bootJar` from a clean clone of the commit
// under test and started from the outside with the web server but without the
// indexer (technical-standards.md 10), on a free port. The page is checked in a
// real Chromium browser. Most tests answer `GET /api/v1/rpc-providers/stats` in
// the browser network layer (like a proxy would), so the answer is known exactly;
// one test uses the real answer of the running service.

const STATS_PATH = '/api/v1/rpc-providers/stats'
const HEADERS = [
  'Name',
  'Kind',
  'Requests',
  'Errors',
  'p80 (ms)',
  'p90 (ms)',
  'p95 (ms)',
  'p99 (ms)',
  'Data delay (seconds)',
]
const NOT_LOADED = 'Statistics could not be loaded.'

/** A 200 stats body written as raw JSON text, so `0.0` and `4.0` stay as written. */
const STATS_BODY_A = `{
  "startedAt": "2026-10-27T10:00:00Z",
  "providers": [
    { "name": "free-1", "kind": "FREE", "requests": 1234567, "errors": 12345,
      "responseTimeMs": { "p80": 90, "p90": 1200, "p95": 123456, "p99": 9876543 },
      "dataDelaySeconds": 0.0 },
    { "name": "free-2", "kind": "FREE", "requests": 120, "errors": 2,
      "responseTimeMs": { "p80": 91, "p90": 121, "p95": 151, "p99": 301 },
      "dataDelaySeconds": 4.0 },
    { "name": "free-3", "kind": "FREE", "requests": 7, "errors": 0,
      "responseTimeMs": { "p80": 10, "p90": 11, "p95": 12, "p99": 13 },
      "dataDelaySeconds": 1.2 },
    { "name": "free-4", "kind": "FREE", "requests": 1000, "errors": 999,
      "responseTimeMs": { "p80": 1000, "p90": 2000, "p95": 3000, "p99": 4000 },
      "dataDelaySeconds": 12.0 },
    { "name": "paid-1", "kind": "PAID", "requests": 0, "errors": 0,
      "responseTimeMs": { "p80": 0, "p90": 0, "p95": 0, "p99": 0 },
      "dataDelaySeconds": null }
  ]
}`
const ROWS_A = [
  ['free-1', 'FREE', '1234567', '12345', '90', '1200', '123456', '9876543', '0.0'],
  ['free-2', 'FREE', '120', '2', '91', '121', '151', '301', '4.0'],
  ['free-3', 'FREE', '7', '0', '10', '11', '12', '13', '1.2'],
  ['free-4', 'FREE', '1000', '999', '1000', '2000', '3000', '4000', '12.0'],
  ['paid-1', 'PAID', '0', '0', '0', '0', '0', '0', 'not known'],
]

const STATS_BODY_B = `{
  "startedAt": "2026-11-02T08:15:30.123+01:00",
  "providers": [
    { "name": "zeta", "kind": "PAID", "requests": 55, "errors": 5,
      "responseTimeMs": { "p80": 1, "p90": 2, "p95": 3, "p99": 4 },
      "dataDelaySeconds": 0.4 }
  ]
}`
const ROWS_B = [['zeta', 'PAID', '55', '5', '1', '2', '3', '4', '0.4']]

type Answer = { status: number; contentType: string; body: string } | 'network-failure'

const json = (status: number, body: string): Answer => ({ status, contentType: 'application/json', body })
const ERROR_BODY = json(503, '{"error":{"code":"DATA_TOO_OLD","message":"Pool data is too old. Try again in a few seconds."}}')
const ERROR_MESSAGE = 'Pool data is too old. Try again in a few seconds.'

/**
 * Answers the stats calls of the page in order. A call waits until the test
 * releases it, so the test can look at the page while the call runs.
 */
class FakeStatsApi {
  calls = 0
  private readonly waiting: { route: Route; answer: Answer }[] = []
  private readonly answers: Answer[] = []

  constructor(private readonly hold: boolean) {}

  async install(page: Page): Promise<void> {
    await page.route(`**${STATS_PATH}`, async (route) => {
      this.calls += 1
      const answer = this.answers.shift()
      if (answer === undefined) throw new Error(`no answer planned for stats call ${this.calls}`)
      if (this.hold) this.waiting.push({ route, answer })
      else await FakeStatsApi.send(route, answer)
    })
  }

  next(...answers: Answer[]): void {
    this.answers.push(...answers)
  }

  async waitForCall(count: number): Promise<void> {
    await expect.poll(() => this.calls).toBe(count)
  }

  async release(): Promise<void> {
    await expect.poll(() => this.waiting.length).toBeGreaterThan(0)
    const { route, answer } = this.waiting.shift()!
    await FakeStatsApi.send(route, answer)
  }

  private static async send(route: Route, answer: Answer): Promise<void> {
    if (answer === 'network-failure') await route.abort('connectionrefused')
    else await route.fulfill({ status: answer.status, contentType: answer.contentType, body: answer.body })
  }
}

let service: WebUiService

test.describe.configure({ mode: 'serial' })

test.beforeAll(async () => {
  test.setTimeout(20 * 60 * 1000)
  service = new WebUiService()
  await service.start()
})

test.afterAll(() => service?.stop())

async function openStats(page: Page, api: FakeStatsApi | null): Promise<void> {
  if (api) await api.install(page)
  const response = await page.goto(`${service.baseUrl}/stats`)
  expect(response?.status()).toBe(200)
  await expect(page.getByRole('heading', { name: 'Provider statistics' })).toBeVisible()
}

const refreshButton = (page: Page) => page.getByRole('button', { name: 'Refresh' })

async function expectTable(page: Page, startedAt: string, rows: string[][]): Promise<void> {
  await expect(page.getByText(`Counted since: ${startedAt}`, { exact: true })).toBeVisible()
  await expect(page.getByRole('table')).toHaveCount(1)
  await expect(page.getByRole('columnheader')).toHaveText(HEADERS)
  const bodyRows = page.getByRole('table').locator('tbody tr')
  await expect(bodyRows).toHaveCount(rows.length)
  for (const [index, row] of rows.entries()) {
    await expect(bodyRows.nth(index).getByRole('cell')).toHaveText(row)
  }
}

/** Only the given text, with no table and no `Counted since` line. */
async function expectOnlyText(page: Page, text: string, absent: string): Promise<void> {
  await expect(page.getByText(text, { exact: true })).toBeVisible()
  await expect(page.getByText(absent)).toHaveCount(0)
  await expect(page.getByRole('table')).toHaveCount(0)
  await expect(page.getByText('Counted since')).toHaveCount(0)
}

test.describe('SOLANADEXA-36 provider statistics page from the outside', () => {
  test('Q-036-1 SOLANADEXA-16 AC 1, 5, 10: the page shows the real API answer of the running service', async ({ page, request }) => {
    const apiResponse = await request.get(`${service.baseUrl}${STATS_PATH}`)
    expect(apiResponse.status()).toBe(200)
    const stats = await apiResponse.json()
    await openStats(page, null)
    const rows = stats.providers.map((p: Record<string, any>) => [
      p.name,
      p.kind,
      String(p.requests),
      String(p.errors),
      String(p.responseTimeMs.p80),
      String(p.responseTimeMs.p90),
      String(p.responseTimeMs.p95),
      String(p.responseTimeMs.p99),
      p.dataDelaySeconds === null ? 'not known' : (p.dataDelaySeconds as number).toFixed(1),
    ])
    expect(rows.length).toBeGreaterThan(0)
    await expectTable(page, stats.startedAt, rows)
  })

  test('Q-036-2 SOLANADEXA-16 AC 10: column headers in the order of 9.4, and the Counted since line as the API gives it', async ({ page }) => {
    const api = new FakeStatsApi(false)
    api.next(json(200, STATS_BODY_B))
    await openStats(page, api)
    await expect(page.getByRole('columnheader')).toHaveText(HEADERS)
    await expect(page.getByText('Counted since: 2026-11-02T08:15:30.123+01:00', { exact: true })).toBeVisible()
  })

  test('Q-036-3 SOLANADEXA-16 AC 1, 5, 6, 7, technical: every provider in API order with every number, no separators, delay 0.0/4.0/1.2/12.0, null is "not known"', async ({ page }) => {
    const api = new FakeStatsApi(false)
    api.next(json(200, STATS_BODY_A))
    await openStats(page, api)
    await expectTable(page, '2026-10-27T10:00:00Z', ROWS_A)
    expect(api.calls).toBe(1)
  })

  test('Q-036-4 SOLANADEXA-16 AC 6: no credit count anywhere on the page', async ({ page }) => {
    const api = new FakeStatsApi(false)
    api.next(json(200, STATS_BODY_A))
    await openStats(page, api)
    await expect(page.getByRole('table')).toBeVisible()
    await expect(page.locator('body')).not.toContainText(/credit/i)
  })

  test('Q-036-5 SOLANADEXA-16 AC 11: first load shows nothing and Refresh is disabled while the call runs; no loading text', async ({ page }) => {
    const api = new FakeStatsApi(true)
    api.next(json(200, STATS_BODY_A))
    await openStats(page, api)
    await api.waitForCall(1)
    await expect(refreshButton(page)).toBeDisabled()
    await expect(page.getByRole('table')).toHaveCount(0)
    await expect(page.getByText('Counted since')).toHaveCount(0)
    await expect(page.locator('body')).not.toContainText(/loading/i)
    await api.release()
    await expectTable(page, '2026-10-27T10:00:00Z', ROWS_A)
    await expect(refreshButton(page)).toBeEnabled()
  })

  test('Q-036-6 SOLANADEXA-16 AC 11, technical: Refresh calls the API again, keeps the old table while running, then shows the new numbers', async ({ page }) => {
    const api = new FakeStatsApi(true)
    api.next(json(200, STATS_BODY_A), json(200, STATS_BODY_B))
    await openStats(page, api)
    await api.release()
    await expectTable(page, '2026-10-27T10:00:00Z', ROWS_A)
    await refreshButton(page).click()
    await api.waitForCall(2)
    await expect(refreshButton(page)).toBeDisabled()
    await expectTable(page, '2026-10-27T10:00:00Z', ROWS_A)
    await expect(page.locator('body')).not.toContainText(/loading/i)
    await api.release()
    await expectTable(page, '2026-11-02T08:15:30.123+01:00', ROWS_B)
    await expect(refreshButton(page)).toBeEnabled()
    expect(api.calls).toBe(2)
  })

  test('Q-036-7 SOLANADEXA-16 AC 12: an 8.1 error answer shows only its message', async ({ page }) => {
    const api = new FakeStatsApi(false)
    api.next(ERROR_BODY)
    await openStats(page, api)
    await expectOnlyText(page, ERROR_MESSAGE, NOT_LOADED)
  })

  test('Q-036-8 SOLANADEXA-16 AC 12: a 500 INTERNAL_ERROR answer shows only "Internal error."', async ({ page }) => {
    const api = new FakeStatsApi(false)
    api.next(json(500, '{"error":{"code":"INTERNAL_ERROR","message":"Internal error."}}'))
    await openStats(page, api)
    await expectOnlyText(page, 'Internal error.', NOT_LOADED)
  })

  const noAnswerCases: [string, Answer][] = [
    ['a network failure', 'network-failure'],
    ['a proxy HTML page with HTTP 502', { status: 502, contentType: 'text/html', body: '<html><body><h1>502 Bad Gateway</h1></body></html>' }],
    ['HTTP 200 with a body that is not JSON', { status: 200, contentType: 'application/json', body: 'not json {' }],
    ['HTTP 200 with JSON that is not a stats body', json(200, '{"hello":"world"}')],
    ['HTTP 503 with JSON that is not an 8.1 body', json(503, '{"message":"busy"}')],
  ]
  noAnswerCases.forEach(([what, answer], index) => {
    test(`Q-036-${9 + index} SOLANADEXA-16 AC 12: ${what} shows only "${NOT_LOADED}"`, async ({ page }) => {
      const api = new FakeStatsApi(false)
      api.next(answer)
      await openStats(page, api)
      await expectOnlyText(page, NOT_LOADED, 'Bad Gateway')
      await expect(page.locator('body')).not.toContainText('busy')
      await expect(page.locator('body')).not.toContainText('hello')
    })
  })

  test('Q-036-14 SOLANADEXA-16 AC 11, 12: while Refresh runs after an error, the error stays and Refresh is disabled; success then removes the error', async ({ page }) => {
    const api = new FakeStatsApi(true)
    api.next(ERROR_BODY, json(200, STATS_BODY_B))
    await openStats(page, api)
    await api.release()
    await expectOnlyText(page, ERROR_MESSAGE, NOT_LOADED)
    await refreshButton(page).click()
    await api.waitForCall(2)
    await expect(refreshButton(page)).toBeDisabled()
    await expect(page.getByText(ERROR_MESSAGE, { exact: true })).toBeVisible()
    await api.release()
    await expectTable(page, '2026-11-02T08:15:30.123+01:00', ROWS_B)
    await expect(page.getByText(ERROR_MESSAGE)).toHaveCount(0)
  })

  test('Q-036-15 SOLANADEXA-16 AC 12: a successful Refresh after "could not be loaded" shows the numbers and removes the text', async ({ page }) => {
    const api = new FakeStatsApi(false)
    api.next('network-failure', json(200, STATS_BODY_A))
    await openStats(page, api)
    await expectOnlyText(page, NOT_LOADED, ERROR_MESSAGE)
    await refreshButton(page).click()
    await expectTable(page, '2026-10-27T10:00:00Z', ROWS_A)
    await expect(page.getByText(NOT_LOADED)).toHaveCount(0)
  })

  test('Q-036-16 SOLANADEXA-16 AC 12: a failed Refresh after a table removes the table and the Counted since line', async ({ page }) => {
    const api = new FakeStatsApi(false)
    api.next(json(200, STATS_BODY_A), ERROR_BODY, 'network-failure')
    await openStats(page, api)
    await expectTable(page, '2026-10-27T10:00:00Z', ROWS_A)
    await refreshButton(page).click()
    await expectOnlyText(page, ERROR_MESSAGE, NOT_LOADED)
    await refreshButton(page).click()
    await expectOnlyText(page, NOT_LOADED, ERROR_MESSAGE)
  })
})
