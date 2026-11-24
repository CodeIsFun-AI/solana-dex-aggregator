import { expect, Page, Route, test } from '@playwright/test'
import { WebUiService } from './web-ui-service'

// SOLANADEXA-76 — Comparison page in the web UI (architecture.md 8.5.3, 9.1, 9.5;
// SOLANADEXA-15 AC 1 to 7 (page), 9, 10, 11, 12; PD-22, PD-23, PD-33, PD-42, PD-43).
// The jar is built with `./gradlew :app:bootJar` from a clean clone of the commit
// under test. QA's test-only main class starts the Spring context with the backend's
// web server but without the indexer (technical-standards.md 10), so no database,
// no RPC provider, and no mainnet is used. The token search and the comparison call
// are answered in the browser network layer, so every answer is known exactly.

const TITLE = 'Solana DEX Aggregator'
const NOT_LOADED = 'Comparison could not be loaded.'
const NOT_VALID = 'Amount not valid.'
const QUICK_SEARCH =
  "Jupiter's no-split search is a quick search. It may not find Jupiter's best single route."
const JUPITER_NOT_AVAILABLE = 'Jupiter quote not available.'
const JUPITER_METIS = 'Jupiter Metis'

/** The 8.2 token form: mint, symbol, decimals. */
interface Token {
  mint: string
  symbol: string
  decimals: number
}

const SOL: Token = { mint: 'So11111111111111111111111111111111111111112', symbol: 'SOL', decimals: 9 }
const USDC: Token = { mint: 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v', symbol: 'USDC', decimals: 6 }
const BONK: Token = { mint: 'DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263', symbol: 'BONK', decimals: 5 }
const NO_SYMBOL: Token = { mint: 'MintWithoutSymbol111111111111111111111111111111', symbol: '', decimals: 6 }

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

/** The 8.5.3 comparison body; `overrides` replaces top-level fields. */
function comparisonBody(overrides: Record<string, unknown> = {}): string {
  return JSON.stringify({
    ours: { quote: oursQuote(), error: null },
    jupiter: jupiterAvailable(),
    difference: '+0.02 %',
    ...overrides,
  })
}

/** A 200 comparison body whose Jupiter side has no quote (architecture.md 8.5.3). */
function notAvailableBody(difference: string | null = null): string {
  return comparisonBody({
    jupiter: {
      name: JUPITER_METIS,
      available: false,
      message: JUPITER_NOT_AVAILABLE,
      inAmount: null,
      outAmount: null,
      route: null,
      limits: null,
    },
    difference,
  })
}

/** Answers the page's token searches and comparison calls in the order the test plans them. */
class FakeApi {
  tokenQueries: string[] = []
  compareUrls: URL[] = []
  private readonly tokenAnswers: Answer[] = []
  private readonly compareAnswers: Answer[] = []
  private readonly waiting: { route: Route; answer: Answer }[] = []

  constructor(private readonly holdCompares = false) {}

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
      if (this.holdCompares) this.waiting.push({ route, answer })
      else await FakeApi.send(route, answer)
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

  /** Answers a held comparison call. `index` 0 is the oldest one still held. */
  async release(index = 0): Promise<void> {
    await expect.poll(() => this.waiting.length).toBeGreaterThan(index)
    const [held] = this.waiting.splice(index, 1)
    await FakeApi.send(held.route, held.answer)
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

/** The text a picker shows for a token: its symbol and mint, or only the mint (PD-13, 9.2). */
function resultText(token: Token): string {
  return token.symbol === '' ? token.mint : `${token.symbol} ${token.mint}`
}

/** The text of the picker's "Picked:" line. */
function pickedText(token: Token): string {
  return token.symbol === '' ? token.mint : `${token.symbol} ${token.mint}`
}

async function openComparePage(page: Page, api: FakeApi | null): Promise<void> {
  if (api) await api.install(page)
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
async function pick(page: Page, api: FakeApi, label: string, token: Token, query = token.symbol || token.mint): Promise<void> {
  api.nextTokens(tokensAnswer(token))
  await search(page, label, query)
  await pickerOf(page, label).getByRole('button', { name: resultText(token), exact: true }).click()
  await expect(pickerOf(page, label).getByTestId('picked-token')).toContainText(pickedText(token))
}

async function pickBoth(page: Page, api: FakeApi, input: Token = SOL, output: Token = USDC): Promise<void> {
  await pick(page, api, 'Input token', input)
  await pick(page, api, 'Output token', output)
}

async function askForComparison(page: Page, amount: string): Promise<void> {
  await amountField(page).fill(amount)
  await compareButton(page).click()
}

/** Nothing on the page starts a call for a short while. */
async function expectNoCallAtAll(page: Page, api: FakeApi): Promise<void> {
  await page.waitForTimeout(400)
  expect(api.tokenQueries).toHaveLength(0)
  expect(api.compareUrls).toHaveLength(0)
}

/** No message about a missing token, and no result text. */
async function expectNoMissingTokenMessage(page: Page): Promise<void> {
  const main = page.getByRole('main')
  await expect(main).not.toContainText(/missing token|token is missing|pick a token|select a token/i)
  await expect(main).not.toContainText(NOT_VALID)
  await expect(main).not.toContainText(NOT_LOADED)
}

/** Only the given text as the result: no quote, no Jupiter part, no fixed line, no amount. */
async function expectOnlyResultText(page: Page, text: string): Promise<void> {
  const main = page.getByRole('main')
  await expect(main.getByText(text, { exact: true })).toBeVisible()
  await expect(main.locator('ul')).toHaveCount(0)
  await expect(main).not.toContainText('Input amount:')
  await expect(main).not.toContainText('Output amount:')
  await expect(main).not.toContainText('Data age:')
  await expect(main.getByRole('heading', { name: JUPITER_METIS })).toHaveCount(0)
  await expect(main).not.toContainText(QUICK_SEARCH)
  if (text !== NOT_LOADED) await expect(main).not.toContainText(NOT_LOADED)
  if (text !== NOT_VALID) await expect(main).not.toContainText(NOT_VALID)
}

/** Only the fixed "could not be loaded" text, with no other result text. */
async function expectOnlyNotLoaded(page: Page): Promise<void> {
  await expectOnlyResultText(page, NOT_LOADED)
}

/** The amount of a comparison call, in the smallest unit. */
function amountOf(url: URL): string | null {
  return url.searchParams.get('amount')
}

/** The visible names of the three boxes (PD-43, SOLANADEXA-15 AC 12). */
const VISIBLE_NAMES = ['Input token', 'Output token', 'Amount'] as const

/**
 * Every name of AC 12 is visible text next to its box, before it, and the box is
 * found by that same name (the visible text is the box's accessible name). The
 * name is a text element of its own, not placeholder text inside the box.
 */
async function expectThreeVisibleNames(page: Page): Promise<void> {
  for (const name of VISIBLE_NAMES) {
    const box = page.getByRole('textbox', { name, exact: true })
    await expect(box).toHaveCount(1)
    await expect(box).toBeVisible()
    await expect(box).toHaveAccessibleName(name)

    const label = page.getByText(name, { exact: true })
    await expect(label).toHaveCount(1)
    await expect(label).toBeVisible()
    expect(await label.evaluate((element) => element.tagName)).toBe('LABEL')
    const before = await label.evaluate(
      (element, boxElement) => Boolean(element.compareDocumentPosition(boxElement as Node) & Node.DOCUMENT_POSITION_FOLLOWING),
      await box.elementHandle(),
    )
    expect(before, `the visible name "${name}" comes before its box`).toBe(true)
  }
}

/** The texts of the result parts, in the order they must appear (architecture.md 9.5). */
async function expectResultOrder(page: Page, texts: string[]): Promise<void> {
  const mainText = await page.getByRole('main').innerText()
  let position = 0
  for (const text of texts) {
    const index = mainText.indexOf(text)
    expect(index, `"${text}" is on the page`).toBeGreaterThanOrEqual(0)
    expect(index, `"${text}" comes after the part before it`).toBeGreaterThanOrEqual(position)
    position = index
  }
}

// ------------------------------------------------------------ the page and names

test.describe('SOLANADEXA-76 comparison page from the outside', () => {
  test('Q-076-1 SOLANADEXA-15 AC 1, AC 9, 9.1: the "Compare" link opens /compare with its heading and its boxes', async ({ page }) => {
    const api = new FakeApi()
    await api.install(page)
    const response = await page.goto(`${service.baseUrl}/`)
    expect(response?.status()).toBe(200)
    await expect(page.getByRole('heading', { name: 'Quote' })).toBeVisible({ timeout: 15_000 })

    const links = page.getByRole('navigation').getByRole('link')
    await expect(links).toHaveText(['Quote', 'Compare', 'Statistics'])
    await links.nth(1).click()
    await expect(page).toHaveURL(`${service.baseUrl}/compare`)
    await expect(page.getByRole('heading', { name: 'Jupiter comparison' })).toBeVisible()
    await expect(page).toHaveTitle(TITLE)

    await expect(inputPicker(page)).toBeVisible()
    await expect(outputPicker(page)).toBeVisible()
    await expect(amountField(page)).toBeVisible()
    await expect(compareButton(page)).toBeVisible()
    await expect(compareButton(page)).toHaveText('Compare')
    await expect(compareButton(page)).toBeDisabled()
    expect(api.tokenQueries).toHaveLength(0)
    expect(api.compareUrls).toHaveLength(0)
  })

  test('Q-076-2 SOLANADEXA-15 AC 12: the three boxes show their visible names before any search or pick', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await expectThreeVisibleNames(page)
    expect(api.tokenQueries).toHaveLength(0)
  })

  test('Q-076-3 SOLANADEXA-15 AC 12: the three visible names stay after both tokens are picked', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await expectThreeVisibleNames(page)
    await pickBoth(page, api)
    await expectThreeVisibleNames(page)
  })

  // ------------------------------------------------------ the button rule (AC 11)

  const missingTokenCases: [id: string, what: string, first: Token | null, second: Token | null][] = [
    ['Q-076-4', 'no token picked', null, null],
    ['Q-076-5', 'only the input token picked', SOL, null],
    ['Q-076-6', 'only the output token picked', null, USDC],
  ]
  for (const [id, what, inputToken, outputToken] of missingTokenCases) {
    test(`${id} SOLANADEXA-15 AC 11: with ${what}, "Compare" is disabled, Enter makes no call, and no message appears`, async ({ page }) => {
      const api = new FakeApi()
      await openComparePage(page, api)
      if (inputToken) await pick(page, api, 'Input token', inputToken)
      if (outputToken) await pick(page, api, 'Output token', outputToken)
      const searchesBefore = api.tokenQueries.length

      await expect(compareButton(page)).toBeDisabled()
      await expect(compareButton(page)).toHaveAttribute('disabled')
      await expect(compareButton(page)).toHaveText('Compare')

      await amountField(page).fill('1.5')
      await amountField(page).press('Enter')
      await page.waitForTimeout(400)
      expect(api.compareUrls).toHaveLength(0)
      // Nothing else on the page starts a call, and a search was not started either.
      expect(api.tokenQueries).toHaveLength(searchesBefore)
      await expectNoMissingTokenMessage(page)
      await expect(compareButton(page)).toBeDisabled()
    })
  }

  test('Q-076-7 SOLANADEXA-15 AC 11: with both tokens picked, "Compare" is enabled with an empty and with any amount text; a failed amount check shows "Amount not valid." and makes no call', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api)
    await expect(compareButton(page)).toBeEnabled()

    await amountField(page).fill('')
    await compareButton(page).click()
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    expect(api.compareUrls).toHaveLength(0)

    await askForComparison(page, 'not an amount')
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    expect(api.compareUrls).toHaveLength(0)

    api.nextCompares(json(200, comparisonBody()))
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)
    await expect(page.getByText('Data age: 2.3 s', { exact: true })).toBeVisible()
    await expect(page.getByText(NOT_VALID)).toHaveCount(0)
  })

  // ------------------------------------------------ the success view (AC 1, 2, 3, 4, 7)

  test('Q-076-8 SOLANADEXA-15 AC 1, AC 2, AC 3, AC 4, AC 7: the page shows our quote, "Jupiter Metis" with its hops, both outputs, both limits, the difference, and the fixed line, in that order', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api)
    api.nextCompares(json(200, comparisonBody()))
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)

    // Our quote (the quote page's display, 9.3).
    await expect(page.getByRole('main').locator('ul').nth(0).getByRole('listitem')).toHaveText([
      'Raydium CLMM: SOL → USDC',
    ])
    await expect(page.getByText('Input amount: 1.5', { exact: true })).toBeVisible()
    await expect(page.getByText('Output amount: 212.345678', { exact: true })).toBeVisible()
    await expect(page.getByText('Data age: 2.3 s', { exact: true })).toBeVisible()

    // Jupiter's quote: the name, its hops, its output, and the two limits.
    await expect(page.getByRole('heading', { name: JUPITER_METIS, exact: true })).toBeVisible()
    await expect(page.getByRole('main').locator('ul').nth(1).getByRole('listitem')).toHaveText([
      'Whirlpool: SOL → USDC',
    ])
    await expect(page.getByText('Output amount: 212.300001', { exact: true })).toBeVisible()
    await expect(page.getByText('FR-1 DEXes only: applied', { exact: true })).toBeVisible()
    await expect(page.getByText('No split routes: applied', { exact: true })).toBeVisible()
    await expect(page.getByText('Difference: +0.02 %', { exact: true })).toBeVisible()

    // The fixed line under every 200 result.
    await expect(page.getByText(QUICK_SEARCH, { exact: true })).toBeVisible()

    // No pass, fail, or verdict text (AC 4).
    const main = page.getByRole('main')
    await expect(main).not.toContainText(/\b(pass|fail|passed|failed|verdict|winner|better|worse)\b/i)

    await expectResultOrder(page, [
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

  test('Q-076-9 SOLANADEXA-15 AC 3: a limit that is not applied shows "not applied" and Jupiter\'s quote is still shown', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api)
    api.nextCompares(
      json(
        200,
        comparisonBody({
          jupiter: jupiterAvailable({ limits: { fr1DexesOnly: 'NOT_APPLIED', noSplitRoutes: 'APPLIED' } }),
        }),
      ),
    )
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)

    await expect(page.getByText('FR-1 DEXes only: not applied', { exact: true })).toBeVisible()
    await expect(page.getByText('No split routes: applied', { exact: true })).toBeVisible()
    await expect(page.getByRole('main').locator('ul').nth(1).getByRole('listitem')).toHaveText([
      'Whirlpool: SOL → USDC',
    ])
    await expect(page.getByText('Output amount: 212.300001', { exact: true })).toBeVisible()
  })

  test('Q-076-10 SOLANADEXA-15 AC 2: a difference of null shows no difference line, and the fixed line is still shown', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api)
    api.nextCompares(json(200, comparisonBody({ difference: null })))
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)

    await expect(page.getByText('Difference:', { exact: false })).toHaveCount(0)
    await expect(page.getByText(QUICK_SEARCH, { exact: true })).toBeVisible()
    await expect(page.getByText('Output amount: 212.300001', { exact: true })).toBeVisible()
  })

  test('Q-076-11 SOLANADEXA-15 AC 2, 9.5 (technical): Jupiter\'s output uses the picked output token\'s decimals, never a route token\'s', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api, SOL, USDC)
    const routeOutput: Token = { mint: NO_SYMBOL.mint, symbol: '', decimals: 9 }
    api.nextCompares(
      json(
        200,
        comparisonBody({
          jupiter: jupiterAvailable({
            outAmount: '123456789',
            route: [
              {
                dex: 'Whirlpool',
                pool: 'PoolWhirlpool11111111111111111111111111111111',
                input: SOL,
                output: routeOutput,
                inAmount: '1500000000',
                outAmount: '123456789',
                bps: 10000,
              },
            ],
          }),
        }),
      ),
    )
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)

    // USDC has 6 decimal places; the route token says 9, which must not be used.
    await expect(page.getByText('Output amount: 123.456789', { exact: true })).toBeVisible()
  })

  test('Q-076-12 SOLANADEXA-15 AC 2, 9.5 (technical): a Jupiter route token with an empty symbol is shown by its mint', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api, SOL, USDC)
    api.nextCompares(
      json(
        200,
        comparisonBody({
          jupiter: jupiterAvailable({
            route: [
              {
                dex: 'Whirlpool',
                pool: 'PoolWhirlpool11111111111111111111111111111111',
                input: SOL,
                output: NO_SYMBOL,
                inAmount: '1500000000',
                outAmount: '212300001',
                bps: 10000,
              },
            ],
          }),
        }),
      ),
    )
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)

    await expect(page.getByRole('main').locator('ul').nth(1).getByRole('listitem')).toHaveText([
      `Whirlpool: SOL → ${NO_SYMBOL.mint}`,
    ])
  })

  // ------------------------------------------------------ Jupiter not available (AC 5)

  test('Q-076-13 SOLANADEXA-15 AC 5: a not-available Jupiter quote shows our quote and "Jupiter quote not available." only, with no limits and no difference', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api)
    api.nextCompares(json(200, notAvailableBody()))
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)

    await expect(page.getByText('Input amount: 1.5', { exact: true })).toBeVisible()
    await expect(page.getByText('Output amount: 212.345678', { exact: true })).toBeVisible()
    await expect(page.getByRole('heading', { name: JUPITER_METIS, exact: true })).toBeVisible()
    await expect(page.getByText(JUPITER_NOT_AVAILABLE, { exact: true })).toBeVisible()
    await expect(page.getByText('FR-1 DEXes only:', { exact: false })).toHaveCount(0)
    await expect(page.getByText('No split routes:', { exact: false })).toHaveCount(0)
    await expect(page.getByText('Difference:', { exact: false })).toHaveCount(0)
    await expect(page.getByRole('main').locator('ul')).toHaveCount(1)
    await expect(page.getByText(QUICK_SEARCH, { exact: true })).toBeVisible()
  })

  // -------------------------------------------------- our error with Jupiter (AC 6)

  test('Q-076-14 SOLANADEXA-15 AC 6: with ours.error the page shows our message and Jupiter\'s part, with no difference', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api)
    const message = 'Pool data is too old. Try again in a few seconds.'
    api.nextCompares(
      json(
        200,
        comparisonBody({
          ours: { quote: null, error: { code: 'DATA_TOO_OLD', message } },
          difference: null,
        }),
      ),
    )
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)

    await expect(page.getByText(message, { exact: true })).toBeVisible()
    await expect(page.getByText('Input amount:')).toHaveCount(0)
    await expect(page.getByRole('heading', { name: JUPITER_METIS, exact: true })).toBeVisible()
    await expect(page.getByRole('main').locator('ul').getByRole('listitem')).toHaveText([
      'Whirlpool: SOL → USDC',
    ])
    await expect(page.getByText('Output amount: 212.300001', { exact: true })).toBeVisible()
    await expect(page.getByText('FR-1 DEXes only: applied', { exact: true })).toBeVisible()
    await expect(page.getByText('No split routes: applied', { exact: true })).toBeVisible()
    await expect(page.getByText('Difference:', { exact: false })).toHaveCount(0)
    await expect(page.getByText(QUICK_SEARCH, { exact: true })).toBeVisible()
  })

  test('Q-076-15 SOLANADEXA-15 AC 6, AC 7: a 400 answer shows only its message, with no Jupiter part and no fixed line', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api)
    api.nextCompares(errorAnswer(400, 'SAME_TOKEN', 'Input and output token are the same.'))
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)
    await expectOnlyResultText(page, 'Input and output token are the same.')
  })

  test('Q-076-16 SOLANADEXA-15 AC 6, AC 7: a 500 answer shows only its message, with no Jupiter part and no fixed line', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api)
    api.nextCompares(errorAnswer(500, 'INTERNAL_ERROR', 'Internal error.'))
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)
    await expectOnlyResultText(page, 'Internal error.')
    await expect(page.locator('body')).not.toContainText('at dexagg')
  })

  // --------------------------------------------------- no 8.1 answer (AC 10, PD-33)

  const noAnswerCases: [id: string, what: string, answer: Answer][] = [
    ['Q-076-17', 'a network failure', 'network-failure'],
    ['Q-076-18', 'a proxy HTML page with HTTP 502', { status: 502, contentType: 'text/html', body: '<html><body><h1>502 Bad Gateway</h1></body></html>' }],
    ['Q-076-19', 'HTTP 200 with JSON that is not a comparison body', json(200, '{"hello":"world"}')],
  ]
  for (const [id, what, answer] of noAnswerCases) {
    test(`${id} SOLANADEXA-15 AC 10: ${what} shows only "${NOT_LOADED}"`, async ({ page }) => {
      const api = new FakeApi()
      await openComparePage(page, api)
      await pickBoth(page, api)
      api.nextCompares(answer)
      await askForComparison(page, '1.5')
      await api.waitForCompareCalls(1)
      await expectOnlyNotLoaded(page)
      await expect(page.locator('body')).not.toContainText('Bad Gateway')
      await expect(page.locator('body')).not.toContainText('hello')
    })
  }

  test('Q-076-20 SOLANADEXA-15 AC 10: the next readable comparison answer replaces the fixed text with its result', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api)
    api.nextCompares('network-failure', json(200, comparisonBody()))
    await askForComparison(page, '1.5')
    await expectOnlyNotLoaded(page)
    await compareButton(page).click()
    await api.waitForCompareCalls(2)
    await expect(page.getByText('Input amount: 1.5', { exact: true })).toBeVisible()
    await expect(page.getByText(NOT_LOADED)).toHaveCount(0)
  })

  test('Q-076-21 SOLANADEXA-15 AC 10: the next readable error answer replaces the fixed text with the API message', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api)
    const message = 'No route found between these tokens.'
    api.nextCompares('network-failure', errorAnswer(422, 'NO_ROUTE_FOUND', message))
    await askForComparison(page, '1.5')
    await expectOnlyNotLoaded(page)
    await compareButton(page).click()
    await api.waitForCompareCalls(2)
    await expect(page.getByText(message, { exact: true })).toBeVisible()
    await expect(page.getByText(NOT_LOADED)).toHaveCount(0)
  })

  test('Q-076-22 SOLANADEXA-15 AC 10: a failed amount check replaces the fixed text with "Amount not valid." and makes no call', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api)
    api.nextCompares('network-failure')
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)
    await expectOnlyNotLoaded(page)
    await askForComparison(page, '.')
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    await expect(page.getByText(NOT_LOADED)).toHaveCount(0)
    expect(api.compareUrls).toHaveLength(1)
  })

  // --------------------------------------------------- only the latest call (technical)

  test('Q-076-23 SOLANADEXA-15 technical: an older answer that arrives after a newer one changes nothing', async ({ page }) => {
    const api = new FakeApi(true)
    await openComparePage(page, api)
    await pickBoth(page, api)
    api.nextCompares(
      json(200, comparisonBody({ ours: { quote: oursQuote({ dataAgeMs: 1000 }), error: null } })),
      json(200, comparisonBody({ ours: { quote: oursQuote({ dataAgeMs: 9000 }), error: null } })),
    )
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)
    await compareButton(page).click()
    await api.waitForCompareCalls(2)
    await api.release(1) // the newer answer
    await expect(page.getByText('Data age: 9.0 s', { exact: true })).toBeVisible()
    await api.release(0) // the older answer
    await page.waitForTimeout(300)
    await expect(page.getByText('Data age: 9.0 s', { exact: true })).toBeVisible()
    await expect(page.getByRole('main')).not.toContainText('Data age: 1.0 s')
  })

  test('Q-076-24 SOLANADEXA-15 technical: a pick while a call runs makes its answer old and clears the result', async ({ page }) => {
    const api = new FakeApi(true)
    await openComparePage(page, api)
    await pickBoth(page, api)
    api.nextCompares(json(200, comparisonBody()))
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)

    await pick(page, api, 'Output token', BONK)
    await api.release()
    await page.waitForTimeout(300)
    const main = page.getByRole('main')
    await expect(main).not.toContainText('Input amount:')
    await expect(main).not.toContainText(JUPITER_METIS)
    await expect(main).not.toContainText(QUICK_SEARCH)
    await expect(compareButton(page)).toBeEnabled()
  })

  test('Q-076-25 SOLANADEXA-15 technical: an older answer that arrives after a failed amount check changes nothing', async ({ page }) => {
    const api = new FakeApi(true)
    await openComparePage(page, api)
    await pickBoth(page, api)
    api.nextCompares(json(200, comparisonBody()))
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)
    await askForComparison(page, '.')
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    await api.release()
    await page.waitForTimeout(300)
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    await expect(page.getByRole('main')).not.toContainText('Input amount:')
  })

  // ------------------------------------------------------- amounts and the API (technical)

  test('Q-076-26 SOLANADEXA-15 AC 1, AC 2 (technical): the call has both mints and the amount in the smallest unit, and the largest amount is the edge', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api, SOL, USDC)

    api.nextCompares(json(200, comparisonBody()))
    await askForComparison(page, '1.5')
    await api.waitForCompareCalls(1)
    const first = api.compareUrls[0]
    expect(first.pathname).toBe('/api/v1/compare')
    expect(first.searchParams.get('inputMint')).toBe(SOL.mint)
    expect(first.searchParams.get('outputMint')).toBe(USDC.mint)
    expect(amountOf(first)).toBe('1500000000')

    api.nextCompares(json(200, comparisonBody()))
    await askForComparison(page, '18446744073.709551615')
    await api.waitForCompareCalls(2)
    expect(amountOf(api.compareUrls[1])).toBe('18446744073709551615')

    await askForComparison(page, '18446744073.709551616')
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    expect(api.compareUrls).toHaveLength(2)
  })

  test('Q-076-27 SOLANADEXA-15 technical: an invalid amount text shows "Amount not valid." and makes no call', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api, SOL, USDC)
    const invalidAmounts = ['.', '1.2.3', '-1', '+1', ' 1', '1 ', 'a', '1e3', '0', '0.0']
    for (const text of invalidAmounts) {
      await amountField(page).fill(text)
      await compareButton(page).click()
      await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    }
    expect(api.compareUrls).toHaveLength(0)
  })

  test('Q-076-28 SOLANADEXA-15 technical: too many decimal places for the input token shows "Amount not valid." and makes no call', async ({ page }) => {
    const api = new FakeApi()
    await openComparePage(page, api)
    await pickBoth(page, api, USDC, SOL)
    await askForComparison(page, '0.0000001')
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    expect(api.compareUrls).toHaveLength(0)
  })
})
