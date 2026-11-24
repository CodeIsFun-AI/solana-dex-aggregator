import { expect, Locator, Page, Route, test } from '@playwright/test'
import { WebUiService } from './web-ui-service'

// SOLANADEXA-118 — the heading "Our quote" above our part of a comparison result
// (architecture.md 8.5.3, 9.1, 9.3, 9.5; SOLANADEXA-15 AC 13; PD-44).
// The jar is built with `./gradlew :app:bootJar` from a clean clone of the commit
// under test. QA's test-only main class starts the Spring context with the backend's
// web server but without the indexer (technical-standards.md 10), so no database,
// no RPC provider, and no mainnet is used. The token search, the comparison call,
// and the quote call are answered in the browser network layer, so every answer is
// known exactly.

const TITLE = 'Solana DEX Aggregator'
const OUR_QUOTE = 'Our quote'
const JUPITER_METIS = 'Jupiter Metis'
const JUPITER_NOT_AVAILABLE = 'Jupiter quote not available.'
const NOT_LOADED = 'Comparison could not be loaded.'
const NOT_VALID = 'Amount not valid.'
const QUICK_SEARCH =
  "Jupiter's no-split search is a quick search. It may not find Jupiter's best single route."

/** The 8.2 token form: mint, symbol, decimals. */
interface Token {
  mint: string
  symbol: string
  decimals: number
}

const SOL: Token = { mint: 'So11111111111111111111111111111111111111112', symbol: 'SOL', decimals: 9 }
const USDC: Token = { mint: 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v', symbol: 'USDC', decimals: 6 }

type Answer = { status: number; contentType: string; body: string } | 'network-failure'

const json = (status: number, body: string): Answer => ({ status, contentType: 'application/json', body })
const tokensAnswer = (...tokens: Token[]): Answer => json(200, JSON.stringify({ tokens }))
const errorAnswer = (status: number, code: string, message: string): Answer =>
  json(status, JSON.stringify({ error: { code, message } }))

/** Our side of the comparison: the 8.3 success body (architecture.md 8.5.3). */
function oursQuote(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    inputToken: SOL,
    outputToken: USDC,
    inAmount: '1500000000',
    outAmount: '212345678',
    dataAgeMs: 2300,
    route: [
      {
        dex: 'Raydium CLMM',
        pool: 'PoolRaydium111111111111111111111111111111111',
        input: SOL,
        output: USDC,
        inAmount: '1500000000',
        outAmount: '212345678',
      },
    ],
    ...overrides,
  }
}

/** An available Jupiter side (architecture.md 8.5.3). */
function jupiterAvailable(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    name: JUPITER_METIS,
    available: true,
    message: null,
    inAmount: '1500000000',
    outAmount: '212300001',
    route: [
      {
        dex: 'Whirlpool',
        pool: 'PoolWhirlpool11111111111111111111111111111111',
        input: SOL,
        output: USDC,
        inAmount: '1500000000',
        outAmount: '212300001',
        bps: 10000,
      },
    ],
    limits: { fr1DexesOnly: 'APPLIED', noSplitRoutes: 'APPLIED' },
    ...overrides,
  }
}

/** The Jupiter side with no quote (architecture.md 8.5.3). */
function jupiterNotAvailable(): Record<string, unknown> {
  return {
    name: JUPITER_METIS,
    available: false,
    message: JUPITER_NOT_AVAILABLE,
    inAmount: null,
    outAmount: null,
    route: null,
    limits: null,
  }
}

/**
 * The 8.5.3 comparison body: our quote, or our error with `ourError`, and the given
 * Jupiter side. There is no "Our quote" text in it: the heading is the page's own.
 */
function comparisonBody(options: {
  ourError?: { code: string; message: string } | null
  jupiter?: Record<string, unknown>
  difference?: string | null
} = {}): string {
  const { ourError = null, jupiter = jupiterAvailable(), difference = '+0.02 %' } = options
  return JSON.stringify({
    ours: {
      quote: ourError === null ? oursQuote() : null,
      error: ourError,
    },
    jupiter,
    difference: ourError === null ? difference : null,
  })
}

/** Answers the page's token searches and comparison calls in the order the test plans them. */
class FakeApi {
  tokenQueries: string[] = []
  compareUrls: URL[] = []
  private readonly tokenAnswers: Answer[] = []
  private readonly compareAnswers: Answer[] = []

  async install(page: Page): Promise<void> {
    await page.route(/\/api\/v1\/tokens(\?.*)?$/, async (route) => {
      this.tokenQueries.push(new URL(route.request().url()).searchParams.get('query') ?? '')
      const answer = this.tokenAnswers.shift()
      if (answer === undefined) throw new Error(`no answer planned for token call ${this.tokenQueries.length}`)
      await FakeApi.send(route, answer)
    })
    await page.route(/\/api\/v1\/compare(\?.*)?$/, async (route) => {
      this.compareUrls.push(new URL(route.request().url()))
      const answer = this.compareAnswers.shift()
      if (answer === undefined) throw new Error(`no answer planned for compare call ${this.compareUrls.length}`)
      await FakeApi.send(route, answer)
    })
  }

  nextTokens(...answers: Answer[]): void {
    this.tokenAnswers.push(...answers)
  }

  nextCompares(...answers: Answer[]): void {
    this.compareAnswers.push(...answers)
  }

  /** Waits until the page has sent this many comparison calls. */
  async waitForCompareCalls(count: number): Promise<void> {
    await expect.poll(() => this.compareUrls.length).toBe(count)
  }

  private static async send(route: Route, answer: Answer): Promise<void> {
    if (answer === 'network-failure') await route.abort('connectionrefused')
    else await route.fulfill({ status: answer.status, contentType: answer.contentType, body: answer.body })
  }
}

let service: WebUiService
let failed = false

test.describe.configure({ mode: 'serial' })

test.beforeAll(async () => {
  test.setTimeout(20 * 60 * 1000)
  service = new WebUiService()
  await service.start()
})

test.afterEach(({}, testInfo) => {
  if (testInfo.status !== testInfo.expectedStatus) failed = true
})

test.afterAll(() => {
  if (failed) console.log(`SERVICE OUTPUT (tail):\n${service?.output().slice(-6000)}`)
  service?.stop()
})

// ---------------------------------------------------------------- page helpers

const inputPicker = (page: Page) => page.locator('div:has(> form > input[aria-label="Input token"])')
const outputPicker = (page: Page) => page.locator('div:has(> form > input[aria-label="Output token"])')
const pickerOf = (page: Page, label: string) => (label === 'Input token' ? inputPicker(page) : outputPicker(page))
const amountField = (page: Page) => page.getByLabel('Amount')
const compareButton = (page: Page) => page.getByRole('button', { name: 'Compare' })
const main = (page: Page) => page.getByRole('main')

/** The heading "Our quote", found the way a user or a screen reader finds a heading. */
const ourQuoteHeading = (page: Page) => page.getByRole('heading', { name: OUR_QUOTE, exact: true })
const jupiterHeading = (page: Page) => page.getByRole('heading', { name: JUPITER_METIS, exact: true })

/** The text a picker shows for a token: its symbol and mint, or only the mint (PD-13, 9.2). */
function pickedText(token: Token): string {
  return token.symbol === '' ? token.mint : `${token.symbol} ${token.mint}`
}

async function openComparePage(page: Page, api: FakeApi): Promise<void> {
  await api.install(page)
  const response = await page.goto(`${service.baseUrl}/compare`)
  expect(response?.status()).toBe(200)
  await expect(page.getByRole('heading', { name: 'Jupiter comparison' })).toBeVisible({ timeout: 15_000 })
  await expect(page).toHaveTitle(TITLE)
}

async function search(page: Page, label: string, text: string): Promise<void> {
  const picker = pickerOf(page, label)
  await picker.getByLabel(label).fill(text)
  await picker.getByRole('button', { name: 'Search' }).click()
}

/** Searches `query`, clicks the one token, and checks the picker's "Picked:" line. */
async function pick(page: Page, api: FakeApi, label: string, token: Token): Promise<void> {
  api.nextTokens(tokensAnswer(token))
  await search(page, label, token.symbol || token.mint)
  await pickerOf(page, label).getByRole('button', { name: `${token.symbol} ${token.mint}`, exact: true }).click()
  await expect(pickerOf(page, label).getByTestId('picked-token')).toContainText(pickedText(token))
}

async function pickBoth(page: Page, api: FakeApi): Promise<void> {
  await pick(page, api, 'Input token', SOL)
  await pick(page, api, 'Output token', USDC)
}

async function askForComparison(page: Page, amount = '1.5'): Promise<void> {
  await amountField(page).fill(amount)
  await compareButton(page).click()
}

/** `earlier` comes before `later` in the document. */
async function expectBefore(earlier: Locator, later: Locator, reason: string): Promise<void> {
  await expect(later).toHaveCount(1)
  const laterElement = await later.elementHandle()
  expect(laterElement, `${reason}: the later part exists`).not.toBeNull()
  const isBefore = await earlier.evaluate(
    (element, other) => Boolean(element.compareDocumentPosition(other as Node) & Node.DOCUMENT_POSITION_FOLLOWING),
    laterElement,
  )
  expect(isBefore, reason).toBe(true)
}

/**
 * The heading "Our quote" is shown once, is a heading of the same element and level
 * as "Jupiter Metis", and comes before it. Every check of SOLANADEXA-15 AC 13 starts
 * with this.
 */
async function expectOurQuoteHeadingAboveJupiter(page: Page): Promise<void> {
  const ours = ourQuoteHeading(page)
  await expect(ours).toHaveCount(1)
  await expect(ours).toBeVisible()
  expect(await ours.innerText()).toBe(OUR_QUOTE)

  // The name appears exactly once on the page: one heading, not a second copy in other text.
  const mainText = await main(page).innerText()
  expect(mainText.split(OUR_QUOTE)).toHaveLength(2)

  // The same heading element and level as "Jupiter Metis".
  const jupiter = jupiterHeading(page)
  await expect(jupiter).toHaveCount(1)
  await expect(jupiter).toBeVisible()
  const [oursTag, jupiterTag] = await Promise.all([
    ours.evaluate((element) => element.tagName),
    jupiter.evaluate((element) => element.tagName),
  ])
  expect(oursTag, 'the same heading element as "Jupiter Metis"').toBe(jupiterTag)
  expect(oursTag).toMatch(/^H[1-6]$/)

  // Above "Jupiter Metis".
  await expectBefore(ours, jupiter, `the heading "${OUR_QUOTE}" comes before the heading "${JUPITER_METIS}"`)
}

/** No heading "Our quote" on the page: the name is nowhere on it. */
async function expectNoOurQuoteHeading(page: Page): Promise<void> {
  await expect(ourQuoteHeading(page)).toHaveCount(0)
  await expect(main(page)).not.toContainText(OUR_QUOTE)
}

/** The texts of the result parts, in the order they must appear (architecture.md 9.5). */
async function expectTextOrder(page: Page, texts: string[]): Promise<void> {
  const mainText = await main(page).innerText()
  let position = 0
  for (const text of texts) {
    const index = mainText.indexOf(text)
    expect(index, `"${text}" is on the page`).toBeGreaterThanOrEqual(0)
    expect(index, `"${text}" comes after the part before it`).toBeGreaterThanOrEqual(position)
    position = index
  }
}

// -------------------------------------------------------- the heading is shown

test('Q-118-1 SOLANADEXA-15 AC 13: with our quote and Jupiter\'s quote, the heading "Our quote" is shown once above our part, at the same level as "Jupiter Metis", and before it', async ({ page }) => {
  const api = new FakeApi()
  await openComparePage(page, api)
  await pickBoth(page, api)
  api.nextCompares(json(200, comparisonBody()))
  await askForComparison(page)
  await api.waitForCompareCalls(1)

  await expectOurQuoteHeadingAboveJupiter(page)

  // Above our hops and our output amount.
  const ourHops = main(page).locator('ul').nth(0)
  await expect(ourHops.getByRole('listitem')).toHaveText(['Raydium CLMM: SOL → USDC'])
  await expectBefore(ourQuoteHeading(page), ourHops, 'the heading comes before our hops')
  const ourOutput = page.getByText('Output amount: 212.345678', { exact: true })
  await expectBefore(ourQuoteHeading(page), ourOutput, 'the heading comes before our output amount')

  // The order of the whole 200 view: heading, our part, "Jupiter Metis", then the rest.
  await expectTextOrder(page, [
    OUR_QUOTE,
    'Raydium CLMM: SOL → USDC',
    'Input amount: 1.5',
    'Output amount: 212.345678',
    'Data age: 2.3 s',
    JUPITER_METIS,
    'Whirlpool: SOL → USDC',
    'Output amount: 212.300001',
    'FR-1 DEXes only: applied',
    'No split routes: applied',
    'Difference: +0.02 %',
    QUICK_SEARCH,
  ])
})

test('Q-118-2 SOLANADEXA-15 AC 13: with our quote and "Jupiter quote not available.", the heading "Our quote" is shown above our hops and our output amount', async ({ page }) => {
  const api = new FakeApi()
  await openComparePage(page, api)
  await pickBoth(page, api)
  api.nextCompares(json(200, comparisonBody({ jupiter: jupiterNotAvailable(), difference: null })))
  await askForComparison(page)
  await api.waitForCompareCalls(1)

  await expectOurQuoteHeadingAboveJupiter(page)

  const ourHops = main(page).locator('ul').nth(0)
  await expect(ourHops.getByRole('listitem')).toHaveText(['Raydium CLMM: SOL → USDC'])
  await expectBefore(ourQuoteHeading(page), ourHops, 'the heading comes before our hops')
  const ourOutput = page.getByText('Output amount: 212.345678', { exact: true })
  await expect(ourOutput).toBeVisible()
  await expectBefore(ourQuoteHeading(page), ourOutput, 'the heading comes before our output amount')

  await expectTextOrder(page, [
    OUR_QUOTE,
    'Raydium CLMM: SOL → USDC',
    'Input amount: 1.5',
    'Output amount: 212.345678',
    'Data age: 2.3 s',
    JUPITER_METIS,
    JUPITER_NOT_AVAILABLE,
    QUICK_SEARCH,
  ])
})

test('Q-118-3 SOLANADEXA-15 AC 13: with our reason and Jupiter\'s quote, the heading "Our quote" is shown above our reason', async ({ page }) => {
  const api = new FakeApi()
  await openComparePage(page, api)
  await pickBoth(page, api)
  const message = 'No route found between these tokens.'
  api.nextCompares(
    json(200, comparisonBody({ ourError: { code: 'NO_ROUTE_FOUND', message } })),
  )
  await askForComparison(page)
  await api.waitForCompareCalls(1)

  await expectOurQuoteHeadingAboveJupiter(page)

  const reason = page.getByText(message, { exact: true })
  await expect(reason).toBeVisible()
  await expectBefore(ourQuoteHeading(page), reason, 'the heading comes before our reason')
  await expect(main(page)).not.toContainText('Input amount:')
  await expect(main(page)).not.toContainText('Output amount: 212.345678')

  await expectTextOrder(page, [
    OUR_QUOTE,
    message,
    JUPITER_METIS,
    'Whirlpool: SOL → USDC',
    'Output amount: 212.300001',
    QUICK_SEARCH,
  ])
})

test('Q-118-4 SOLANADEXA-15 AC 13: with our reason and "Jupiter quote not available.", the heading "Our quote" is shown above our reason', async ({ page }) => {
  const api = new FakeApi()
  await openComparePage(page, api)
  await pickBoth(page, api)
  const message = 'No route found between these tokens.'
  api.nextCompares(
    json(
      200,
      comparisonBody({
        ourError: { code: 'NO_ROUTE_FOUND', message },
        jupiter: jupiterNotAvailable(),
        difference: null,
      }),
    ),
  )
  await askForComparison(page)
  await api.waitForCompareCalls(1)

  await expectOurQuoteHeadingAboveJupiter(page)

  const reason = page.getByText(message, { exact: true })
  await expect(reason).toBeVisible()
  await expectBefore(ourQuoteHeading(page), reason, 'the heading comes before our reason')

  await expectTextOrder(page, [OUR_QUOTE, message, JUPITER_METIS, JUPITER_NOT_AVAILABLE, QUICK_SEARCH])
})

// ------------------------------------------------------ the heading is not shown

const ourReasonCases: [id: string, reasonCode: string, reasonMessage: string][] = [
  ['Q-118-5', 'AMOUNT_NOT_VALID', 'Amount not valid.'],
  ['Q-118-6', 'SAME_TOKEN', 'Input and output token are the same.'],
]
for (const [id, code, message] of ourReasonCases) {
  test(`${id} SOLANADEXA-15 AC 13, AC 6: a 400 answer (${code}) shows only its message, with no "Our quote" heading`, async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api)
    api.nextCompares(errorAnswer(400, code, message))
    await askForComparison(page)
    await api.waitForCompareCalls(1)

    await expect(main(page).getByText(message, { exact: true })).toBeVisible()
    await expectNoOurQuoteHeading(page)
    await expect(jupiterHeading(page)).toHaveCount(0)
    await expect(main(page)).not.toContainText(QUICK_SEARCH)
    await expect(main(page)).not.toContainText(JUPITER_METIS)
  })
}

test('Q-118-7 SOLANADEXA-15 AC 13 (technical): a 500 answer shows only its message, with no "Our quote" heading', async ({ page }) => {
  const api = new FakeApi()
  await openComparePage(page, api)
  await pickBoth(page, api)
  api.nextCompares(errorAnswer(500, 'INTERNAL_ERROR', 'Internal error.'))
  await askForComparison(page)
  await api.waitForCompareCalls(1)

  await expect(main(page).getByText('Internal error.', { exact: true })).toBeVisible()
  await expectNoOurQuoteHeading(page)
  await expect(jupiterHeading(page)).toHaveCount(0)
  await expect(main(page)).not.toContainText(QUICK_SEARCH)
})

const noAnswerCases: [id: string, what: string, answer: Answer][] = [
  ['Q-118-8', 'a network failure', 'network-failure'],
  ['Q-118-8b', 'a proxy HTML page with HTTP 502', { status: 502, contentType: 'text/html', body: '<html><body><h1>502 Bad Gateway</h1></body></html>' }],
]
for (const [id, what, answer] of noAnswerCases) {
  test(`${id} SOLANADEXA-15 AC 13, AC 10: ${what} shows only "${NOT_LOADED}", with no "Our quote" heading`, async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api)
    api.nextCompares(answer)
    await askForComparison(page)
    await api.waitForCompareCalls(1)

    await expect(main(page).getByText(NOT_LOADED, { exact: true })).toBeVisible()
    await expectNoOurQuoteHeading(page)
    await expect(jupiterHeading(page)).toHaveCount(0)
    await expect(main(page).locator('ul')).toHaveCount(0)
    await expect(main(page)).not.toContainText(QUICK_SEARCH)
    await expect(page.locator('body')).not.toContainText('Bad Gateway')
  })
}

test('Q-118-9 SOLANADEXA-15 AC 13, AC 11: a failed amount check shows only "Amount not valid.", with no "Our quote" heading, and makes no call', async ({ page }) => {
  const api = new FakeApi()
  await openComparePage(page, api)
  await pickBoth(page, api)
  await askForComparison(page, '.')

  await expect(main(page).getByText(NOT_VALID, { exact: true })).toBeVisible()
  await expectNoOurQuoteHeading(page)
  await expect(jupiterHeading(page)).toHaveCount(0)
  await page.waitForTimeout(400)
  expect(api.compareUrls).toHaveLength(0)
})

test('Q-118-10 SOLANADEXA-15 AC 13 (technical): a 200 answer with no Jupiter part is no comparison body, so it shows "Comparison could not be loaded." and no "Our quote" heading', async ({ page }) => {
  const api = new FakeApi()
  await openComparePage(page, api)
  await pickBoth(page, api)
  // A 200 body without `jupiter` is not the 8.5.3 comparison body (technical-standards.md 12).
  api.nextCompares(json(200, JSON.stringify({ ours: { quote: oursQuote(), error: null }, difference: null })))
  await askForComparison(page)
  await api.waitForCompareCalls(1)

  await expect(main(page).getByText(NOT_LOADED, { exact: true })).toBeVisible()
  await expectNoOurQuoteHeading(page)
  await expect(jupiterHeading(page)).toHaveCount(0)
  await expect(main(page)).not.toContainText('Input amount:')
})

// ------------------------------------------- the heading is the page's own name

test('Q-118-11 SOLANADEXA-15 AC 13 (technical), PD-44: the heading is the page\'s own text, not a part of the result: it appears with a body that does not contain it, goes away with an error answer, and comes back with the next 200 answer', async ({ page }) => {
  const api = new FakeApi()
  await openComparePage(page, api)
  await pickBoth(page, api)

  const body = comparisonBody()
  expect(body).not.toContain(OUR_QUOTE)
  api.nextCompares(json(200, body))
  await askForComparison(page)
  await api.waitForCompareCalls(1)
  await expectOurQuoteHeadingAboveJupiter(page)

  // Our service refuses the next call: only its message, and the heading goes away.
  const message = 'Input and output token are the same.'
  api.nextCompares(errorAnswer(400, 'SAME_TOKEN', message))
  await askForComparison(page, '2')
  await api.waitForCompareCalls(2)
  await expect(main(page).getByText(message, { exact: true })).toBeVisible()
  await expectNoOurQuoteHeading(page)

  // The next 200 answer brings the heading back, once.
  api.nextCompares(json(200, comparisonBody()))
  await askForComparison(page, '3')
  await api.waitForCompareCalls(3)
  await expectOurQuoteHeadingAboveJupiter(page)
})

// --------------------------------------------- the quote page does not show it

test('Q-118-12 SOLANADEXA-15 AC 13 (technical), PD-44: the quote page shows the same quote display and no "Our quote" heading', async ({ page }) => {
  const api = new FakeApi()
  await page.route(/\/api\/v1\/quote(\?.*)?$/, async (route) => {
    await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(oursQuote()) })
  })
  await api.install(page)
  const response = await page.goto(`${service.baseUrl}/`)
  expect(response?.status()).toBe(200)
  await expect(page.getByRole('heading', { name: 'Quote', exact: true })).toBeVisible({ timeout: 15_000 })
  await expect(page).toHaveTitle(TITLE)

  await pickBoth(page, api)
  await amountField(page).fill('1.5')
  await page.getByRole('button', { name: 'Get quote' }).click()

  await expect(page.getByText('Input amount: 1.5', { exact: true })).toBeVisible()
  await expect(page.getByText('Output amount: 212.345678', { exact: true })).toBeVisible()
  await expect(page.getByText('Data age: 2.3 s', { exact: true })).toBeVisible()
  await expectNoOurQuoteHeading(page)
})
