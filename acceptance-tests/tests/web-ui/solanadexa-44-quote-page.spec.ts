import { expect, Page, Route, test } from '@playwright/test'
import { WebUiService } from './web-ui-service'

// SOLANADEXA-44 — Quote page in the web UI (architecture.md 8.3, 9.2, 9.3;
// SOLANADEXA-14 AC 1 to 6, 9, 10; the web side of SOLANADEXA-12 AC 5, 7, 10, 11).
// The jar is built with `./gradlew :app:bootJar` from a clean clone of the commit
// under test. QA's test-only main class starts the Spring context with the backend's
// web server but without the indexer (technical-standards.md 10), so no database,
// no RPC provider, and no mainnet is used. The token search and the quote call are
// answered in the browser network layer, so every answer is known exactly.

const TITLE = 'Solana DEX Aggregator'
const NOT_LOADED = 'Quote could not be loaded.'
const NOT_VALID = 'Amount not valid.'
const TOKENS_NOT_LOADED = 'Tokens could not be loaded.'
const NO_MATCH = 'No matching tokens.'

/** The 8.2 token form: mint, symbol, decimals. */
interface Token {
  mint: string
  symbol: string
  decimals: number
}

const SOL: Token = { mint: 'So11111111111111111111111111111111111111112', symbol: 'SOL', decimals: 9 }
const USDC: Token = { mint: 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v', symbol: 'USDC', decimals: 6 }
const USDC_SECOND: Token = { mint: 'UsdcSecondToken111111111111111111111111111111', symbol: 'USDC', decimals: 6 }
const BONK: Token = { mint: 'DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263', symbol: 'BONK', decimals: 5 }
const NO_SYMBOL: Token = { mint: 'MintWithoutSymbol111111111111111111111111111111', symbol: '', decimals: 6 }
const ZERO_DECIMALS: Token = { mint: 'ZeroDecimalsToken11111111111111111111111111111', symbol: 'ZERO', decimals: 0 }

type Answer = { status: number; contentType: string; body: string } | 'network-failure'

const json = (status: number, body: string): Answer => ({ status, contentType: 'application/json', body })
const tokensAnswer = (...tokens: Token[]): Answer => json(200, JSON.stringify({ tokens }))
const errorAnswer = (status: number, code: string, message: string, contentType = 'application/json'): Answer =>
  json(status, JSON.stringify({ error: { code, message } }))

const TOKEN_NOT_FOUND_MESSAGE = 'Token not found.'

/** The 8.3 success body; `overrides` replaces top-level fields. */
function quoteBody(overrides: Record<string, unknown> = {}): string {
  return JSON.stringify({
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
  })
}

/** Answers the page's token searches and quote calls in the order the test plans them. */
class FakeApi {
  tokenQueries: string[] = []
  quoteUrls: URL[] = []
  private readonly tokenAnswers: Answer[] = []
  private readonly quoteAnswers: Answer[] = []
  private readonly waiting: { route: Route; answer: Answer }[] = []

  constructor(private readonly holdQuotes = false) {}

  async install(page: Page): Promise<void> {
    await page.route(/\/api\/v1\/tokens(\?.*)?$/, async (route) => {
      this.tokenQueries.push(new URL(route.request().url()).searchParams.get('query') ?? '')
      const answer = this.tokenAnswers.shift()
      if (answer === undefined) throw new Error(`no answer planned for token call ${this.tokenQueries.length}`)
      await FakeApi.send(route, answer)
    })
    await page.route(/\/api\/v1\/quote(\?.*)?$/, async (route) => {
      this.quoteUrls.push(new URL(route.request().url()))
      const answer = this.quoteAnswers.shift()
      if (answer === undefined) throw new Error(`no answer planned for quote call ${this.quoteUrls.length}`)
      if (this.holdQuotes) this.waiting.push({ route, answer })
      else await FakeApi.send(route, answer)
    })
  }

  nextTokens(...answers: Answer[]): void {
    this.tokenAnswers.push(...answers)
  }

  nextQuotes(...answers: Answer[]): void {
    this.quoteAnswers.push(...answers)
  }

  /** Waits until the page has sent this many quote calls. */
  async waitForQuoteCalls(count: number): Promise<void> {
    await expect.poll(() => this.quoteUrls.length).toBe(count)
  }

  /** Answers a held quote call. `index` 0 is the oldest one still held. */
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
const quoteButton = (page: Page) => page.getByRole('button', { name: 'Get quote' })
const resultList = (page: Page) => page.getByRole('main').getByRole('list')

/** The text a picker shows for a token: its symbol and mint, or only the mint (PD-13, 9.2). */
function resultText(token: Token): string {
  return token.symbol === '' ? token.mint : `${token.symbol} ${token.mint}`
}

/** The text of the picker's "Picked:" line. */
function pickedText(token: Token): string {
  return token.symbol === '' ? token.mint : `${token.symbol} ${token.mint}`
}

async function openQuotePage(page: Page, api: FakeApi | null): Promise<void> {
  if (api) await api.install(page)
  const response = await page.goto(`${service.baseUrl}/`)
  expect(response?.status()).toBe(200)
  await expect(page.getByRole('heading', { name: 'Quote' })).toBeVisible({ timeout: 15_000 })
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

async function askForQuote(page: Page, amount: string): Promise<void> {
  await amountField(page).fill(amount)
  await quoteButton(page).click()
}

/** Nothing on the page starts a call for a short while. */
async function expectNoCallAtAll(page: Page, api: FakeApi): Promise<void> {
  await page.waitForTimeout(400)
  expect(api.tokenQueries).toHaveLength(0)
  expect(api.quoteUrls).toHaveLength(0)
}

/** No message about a missing token, and no result text. */
async function expectNoMissingTokenMessage(page: Page): Promise<void> {
  const main = page.getByRole('main')
  await expect(main).not.toContainText(/missing token|token is missing|pick a token|select a token/i)
  await expect(main).not.toContainText(NOT_VALID)
  await expect(main).not.toContainText(NOT_LOADED)
}

/** Only the given text as the result: no route, no amounts, no fixed failure text. */
async function expectOnlyResultText(page: Page, text: string): Promise<void> {
  await expect(page.getByRole('main').getByText(text, { exact: true })).toBeVisible()
  await expect(page.getByRole('main').locator('ul')).toHaveCount(0)
  const main = page.getByRole('main')
  await expect(main).not.toContainText('Input amount:')
  await expect(main).not.toContainText('Output amount:')
  await expect(main).not.toContainText('Data age:')
  if (text !== NOT_LOADED) await expect(main).not.toContainText(NOT_LOADED)
  if (text !== NOT_VALID) await expect(main).not.toContainText(NOT_VALID)
}

/** Only the fixed "could not be loaded" text, with no other result text. */
async function expectOnlyNotLoaded(page: Page): Promise<void> {
  await expectOnlyResultText(page, NOT_LOADED)
}

/** The amount of a quote call, in the smallest unit. */
function amountOf(url: URL): string | null {
  return url.searchParams.get('amount')
}

/** The visible names of the three boxes (PD-43, SOLANADEXA-14 AC 11). */
const VISIBLE_NAMES = ['Input token', 'Output token', 'Amount'] as const

/**
 * Every name of AC 11 is visible text next to its box, before it, and the box is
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

// ------------------------------------------------------------------- the page

test.describe('SOLANADEXA-44 quote page from the outside', () => {
  test('Q-044-1 SOLANADEXA-14 AC 5 (FX-7): the page has no wallet connection and no swap action', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await expect(inputPicker(page)).toBeVisible()
    await expect(outputPicker(page)).toBeVisible()
    await expect(amountField(page)).toBeVisible()
    await expect(quoteButton(page)).toBeVisible()

    await expect(page.getByRole('button')).toHaveText(['Search', 'Search', 'Get quote'])
    const body = page.locator('body')
    await expect(body).not.toContainText(/wallet/i)
    await expect(body).not.toContainText(/\bconnect\b/i)
    await expect(body).not.toContainText(/\bswap\b/i)
    expect(api.tokenQueries).toHaveLength(0)
    expect(api.quoteUrls).toHaveLength(0)
  })

  test('Q-044-2 SOLANADEXA-14 AC 1: both tokens are picked with the pickers, one by symbol and one by address', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await pick(page, api, 'Input token', SOL, 'SOL')
    await pick(page, api, 'Output token', USDC, USDC.mint)
    expect(api.tokenQueries).toEqual(['SOL', USDC.mint])
    await expect(inputPicker(page).getByTestId('picked-token')).toHaveText(`Picked: ${pickedText(SOL)}`)
    await expect(outputPicker(page).getByTestId('picked-token')).toHaveText(`Picked: ${pickedText(USDC)}`)
  })

  // ---------------------------------------- the visible names (AC 11, PD-43)

  test('Q-114-1 SOLANADEXA-14 AC 11: the three boxes show their visible names before any search or pick', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await expectThreeVisibleNames(page)
    expect(api.tokenQueries).toHaveLength(0)
  })

  test('Q-114-2 SOLANADEXA-14 AC 11: the three visible names stay after both tokens are picked', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await expectThreeVisibleNames(page)
    await pickBoth(page, api)
    await expectThreeVisibleNames(page)
  })

  test('Q-114-3 SOLANADEXA-14 AC 11, 9.2: each picker keeps its visible name with results, after an error, and after a failed search', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    for (const label of ['Input token', 'Output token'] as const) {
      api.nextTokens(tokensAnswer(USDC, BONK))
      await search(page, label, 'USDC')
      await expect(pickerOf(page, label).getByRole('listitem')).toHaveCount(2)
      await expectThreeVisibleNames(page)

      api.nextTokens(errorAnswer(404, 'TOKEN_NOT_FOUND', TOKEN_NOT_FOUND_MESSAGE))
      await search(page, label, 'missing')
      await expect(pickerOf(page, label).getByText(TOKEN_NOT_FOUND_MESSAGE, { exact: true })).toBeVisible()
      await expectThreeVisibleNames(page)

      api.nextTokens('network-failure')
      await search(page, label, 'USDC')
      await expect(pickerOf(page, label).getByText(TOKENS_NOT_LOADED, { exact: true })).toBeVisible()
      await expectThreeVisibleNames(page)
    }
  })

  // ------------------------------------------------ the token picker, both pickers

  for (const label of ['Input token', 'Output token'] as const) {
    const side = label === 'Input token' ? 'input' : 'output'
    const base = label === 'Input token' ? 3 : 4

    test(`Q-044-${base} SOLANADEXA-14 AC 1, SOLANADEXA-12 AC 5: the ${side} picker lists several matches in API order`, async ({ page }) => {
      const api = new FakeApi()
      await openQuotePage(page, api)
      api.nextTokens(tokensAnswer(USDC, BONK, USDC_SECOND))
      await search(page, label, 'US')
      const items = pickerOf(page, label).getByRole('listitem')
      await expect(items).toHaveText([resultText(USDC), resultText(BONK), resultText(USDC_SECOND)])
      expect(api.tokenQueries).toEqual(['US'])
    })

    test(`Q-044-${base + 2} SOLANADEXA-14 AC 1, SOLANADEXA-12 AC 5: an address search in the ${side} picker gives one token and a pick`, async ({ page }) => {
      const api = new FakeApi()
      await openQuotePage(page, api)
      api.nextTokens(tokensAnswer(BONK))
      await search(page, label, BONK.mint)
      await expect(pickerOf(page, label).getByRole('listitem')).toHaveText([resultText(BONK)])
      await pickerOf(page, label).getByRole('button', { name: resultText(BONK), exact: true }).click()
      await expect(pickerOf(page, label).getByTestId('picked-token')).toHaveText(`Picked: ${pickedText(BONK)}`)
      expect(api.tokenQueries).toEqual([BONK.mint])
    })

    test(`Q-044-${base + 4} SOLANADEXA-14 AC 1, SOLANADEXA-12 AC 5, 11: the ${side} picker shows "${NO_MATCH}" for an unmatched, an empty, and a spaces-only search`, async ({ page }) => {
      const api = new FakeApi()
      await openQuotePage(page, api)
      const picker = pickerOf(page, label)

      api.nextTokens(tokensAnswer())
      await search(page, label, 'XYZ')
      await expect(picker.getByText(NO_MATCH, { exact: true })).toBeVisible()
      await expect(picker.getByRole('list')).toHaveCount(0)

      api.nextTokens(tokensAnswer())
      await search(page, label, '')
      await expect(picker.getByText(NO_MATCH, { exact: true })).toBeVisible()

      api.nextTokens(tokensAnswer())
      await search(page, label, '   ')
      await expect(picker.getByText(NO_MATCH, { exact: true })).toBeVisible()

      expect(api.tokenQueries).toEqual(['XYZ', '', '   '])
    })

    test(`Q-044-${base + 6} SOLANADEXA-14 AC 1, SOLANADEXA-12 AC 5: the ${side} picker shows the TOKEN_NOT_FOUND message and no list`, async ({ page }) => {
      const api = new FakeApi()
      await openQuotePage(page, api)
      api.nextTokens(errorAnswer(404, 'TOKEN_NOT_FOUND', TOKEN_NOT_FOUND_MESSAGE))
      await search(page, label, 'NoSuchTokenAddress')
      await expect(pickerOf(page, label).getByText(TOKEN_NOT_FOUND_MESSAGE, { exact: true })).toBeVisible()
      await expect(pickerOf(page, label).getByRole('list')).toHaveCount(0)
      await expect(pickerOf(page, label).getByText(NO_MATCH)).toHaveCount(0)
    })

    test(`Q-044-${base + 8} SOLANADEXA-14 AC 1, SOLANADEXA-12 AC 10: a failed search in the ${side} picker shows only "${TOKENS_NOT_LOADED}"`, async ({ page }) => {
      const api = new FakeApi()
      await openQuotePage(page, api)
      api.nextTokens('network-failure')
      await search(page, label, 'USDC')
      const picker = pickerOf(page, label)
      await expect(picker.getByText(TOKENS_NOT_LOADED, { exact: true })).toBeVisible()
      await expect(picker.getByRole('list')).toHaveCount(0)
      await expect(picker.getByText(NO_MATCH)).toHaveCount(0)
    })

    test(`Q-044-${base + 10} SOLANADEXA-14 AC 1, SOLANADEXA-12 AC 7: a token with no symbol in the ${side} picker is shown and picked by its mint`, async ({ page }) => {
      const api = new FakeApi()
      await openQuotePage(page, api)
      api.nextTokens(tokensAnswer(NO_SYMBOL))
      await search(page, label, NO_SYMBOL.mint)
      const button = pickerOf(page, label).getByRole('button', { name: NO_SYMBOL.mint, exact: true })
      await expect(button).toHaveText(NO_SYMBOL.mint)
      await button.click()
      await expect(pickerOf(page, label).getByTestId('picked-token')).toHaveText(`Picked: ${NO_SYMBOL.mint}`)
    })
  }

  // ------------------------------------------------------ the button rule (AC 10)

  const missingTokenCases: [id: string, what: string, first: Token | null, second: Token | null][] = [
    ['Q-044-15', 'no token picked', null, null],
    ['Q-044-16', 'only the input token picked', SOL, null],
    ['Q-044-17', 'only the output token picked', null, USDC],
  ]
  for (const [id, what, inputToken, outputToken] of missingTokenCases) {
    test(`${id} SOLANADEXA-14 AC 10: with ${what}, "Get quote" is disabled, Enter makes no call, and no message appears`, async ({ page }) => {
      const api = new FakeApi()
      await openQuotePage(page, api)
      if (inputToken) await pick(page, api, 'Input token', inputToken)
      if (outputToken) await pick(page, api, 'Output token', outputToken)
      const searchesBefore = api.tokenQueries.length

      await expect(quoteButton(page)).toBeDisabled()
      await expect(quoteButton(page)).toHaveAttribute('disabled')
      await expect(quoteButton(page)).toHaveText('Get quote')

      await amountField(page).fill('1.5')
      await amountField(page).press('Enter')
      await page.waitForTimeout(400)
      expect(api.quoteUrls).toHaveLength(0)
      // Nothing else on the page starts a call, and a search was not started either.
      expect(api.tokenQueries).toHaveLength(searchesBefore)
      await expectNoMissingTokenMessage(page)
      await expect(quoteButton(page)).toBeDisabled()
    })
  }

  test('Q-044-18 SOLANADEXA-14 AC 10: with both tokens picked, "Get quote" is enabled with an empty and with any amount text; a failed amount check shows "Amount not valid." and makes no call', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await pickBoth(page, api)
    await expect(quoteButton(page)).toBeEnabled()

    await amountField(page).fill('')
    await quoteButton(page).click()
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    expect(api.quoteUrls).toHaveLength(0)

    await askForQuote(page, 'not an amount')
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    expect(api.quoteUrls).toHaveLength(0)

    await amountField(page).fill('1.5')
    await expect(quoteButton(page)).toBeEnabled()
    expect(api.quoteUrls).toHaveLength(0)
  })

  test('Q-044-19 SOLANADEXA-14 AC 10: "Get quote" stays enabled while a call runs', async ({ page }) => {
    const api = new FakeApi(true)
    await openQuotePage(page, api)
    await pickBoth(page, api)
    api.nextQuotes(json(200, quoteBody()))
    await askForQuote(page, '1.5')
    await api.waitForQuoteCalls(1)
    await expect(quoteButton(page)).toBeEnabled()
    await api.release()
    await expect(page.getByText('Input amount: 1.5', { exact: true })).toBeVisible()
    await expect(quoteButton(page)).toBeEnabled()
  })

  // --------------------------------------------- the amount and the API call (AC 2)

  test('Q-044-20 SOLANADEXA-14 AC 2: an amount in token units becomes the right smallest-unit amount in the API call', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await pickBoth(page, api, SOL, USDC)
    api.nextQuotes(json(200, quoteBody()))
    await askForQuote(page, '1.5')
    await api.waitForQuoteCalls(1)
    const url = api.quoteUrls[0]
    expect(url.pathname).toBe('/api/v1/quote')
    expect(url.searchParams.get('inputMint')).toBe(SOL.mint)
    expect(url.searchParams.get('outputMint')).toBe(USDC.mint)
    expect(amountOf(url)).toBe('1500000000')
  })

  const conversionCases: [id: string, input: Token, text: string, expected: string][] = [
    ['Q-044-23', SOL, '.5', '500000000'],
    ['Q-044-24', SOL, '5.', '5000000000'],
    ['Q-044-21', ZERO_DECIMALS, '5', '5'],
    ['Q-044-22', USDC, '0.000001', '1'],
  ]
  for (const [id, input, text, expected] of conversionCases) {
    test(`${id} SOLANADEXA-14 AC 2 (technical): "${text}" with ${String(input.decimals)} decimal places calls the API with amount=${expected}`, async ({ page }) => {
      const api = new FakeApi()
      await openQuotePage(page, api)
      await pickBoth(page, api, input, USDC)
      api.nextQuotes(json(200, quoteBody({ inputToken: input })))
      await askForQuote(page, text)
      await api.waitForQuoteCalls(1)
      expect(amountOf(api.quoteUrls[0])).toBe(expected)
      await expect(page.getByText(NOT_VALID)).toHaveCount(0)
    })
  }

  test('Q-044-25 SOLANADEXA-14 AC 2 (technical): the largest amount is accepted, and one smallest unit more is refused with no call', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await pickBoth(page, api, SOL, USDC)
    api.nextQuotes(json(200, quoteBody()))
    await askForQuote(page, '18446744073.709551615')
    await api.waitForQuoteCalls(1)
    expect(amountOf(api.quoteUrls[0])).toBe('18446744073709551615')

    await askForQuote(page, '18446744073.709551616')
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    expect(api.quoteUrls).toHaveLength(1)
  })

  const invalidAmounts = ['.', '1.2.3', '-1', '+1', ' 1', '1 ', 'a', '1e3', '0', '0.0']
  test(`Q-044-26 SOLANADEXA-14 AC 4 (technical): the texts ${JSON.stringify(invalidAmounts)} show "Amount not valid." and make no call`, async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await pickBoth(page, api, SOL, USDC)
    for (const text of invalidAmounts) {
      await amountField(page).fill(text)
      await quoteButton(page).click()
      await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    }
    expect(api.quoteUrls).toHaveLength(0)
  })

  test('Q-044-27 SOLANADEXA-14 AC 4 (technical): too many decimal places for the input token shows "Amount not valid." and makes no call', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await pickBoth(page, api, USDC, SOL)
    await askForQuote(page, '0.0000001')
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    expect(api.quoteUrls).toHaveLength(0)
  })

  // ------------------------------------------------------------ the success view (AC 3)

  test('Q-044-28 SOLANADEXA-14 AC 3: the page shows the route, the exact amounts in token units, and the data age with one decimal place', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await pickBoth(page, api)
    const hopOne = {
      dex: 'Raydium CLMM',
      pool: 'PoolRaydium111111111111111111111111111111111',
      input: SOL,
      output: USDC,
      inAmount: '1500000000',
      outAmount: '212345678',
    }
    const hopTwo = {
      dex: 'Orca Whirlpools',
      pool: 'PoolOrca1111111111111111111111111111111111111',
      input: USDC,
      output: BONK,
      inAmount: '212345678',
      outAmount: '9000000000',
    }
    api.nextQuotes(
      json(
        200,
        quoteBody({
          route: [hopOne, hopTwo],
          outAmount: '9000000000',
          outputToken: BONK,
          dataAgeMs: 2300,
        }),
      ),
    )
    await askForQuote(page, '1.5')
    await api.waitForQuoteCalls(1)

    await expect(resultList(page).getByRole('listitem')).toHaveText([
      'Raydium CLMM: SOL → USDC',
      'Orca Whirlpools: USDC → BONK',
    ])
    await expect(page.getByText('Input amount: 1.5', { exact: true })).toBeVisible()
    await expect(page.getByText('Output amount: 90000', { exact: true })).toBeVisible()
    await expect(page.getByText('Data age: 2.3 s', { exact: true })).toBeVisible()
  })

  test('Q-044-29 SOLANADEXA-14 AC 3 (technical): a route token with no symbol is shown by its mint', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await pickBoth(page, api, SOL, NO_SYMBOL)
    api.nextQuotes(
      json(
        200,
        quoteBody({
          outputToken: NO_SYMBOL,
          route: [
            {
              dex: 'Meteora DLMM',
              pool: 'PoolMeteora11111111111111111111111111111111111',
              input: SOL,
              output: NO_SYMBOL,
              inAmount: '1500000000',
              outAmount: '212345678',
            },
          ],
        }),
      ),
    )
    await askForQuote(page, '1.5')
    await expect(resultList(page).getByRole('listitem')).toHaveText([`Meteora DLMM: SOL → ${NO_SYMBOL.mint}`])
  })

  const ageCases: [ms: number, text: string][] = [
    [0, '0.0'],
    [150, '0.2'],
    [250, '0.3'],
    [1150, '1.2'],
    [2300, '2.3'],
    [9999, '10.0'],
  ]
  test('Q-044-30 SOLANADEXA-14 AC 3: the data age is dataAgeMs / 1000 with one decimal place, also at ties', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await pickBoth(page, api)
    for (const [ms, text] of ageCases) {
      api.nextQuotes(json(200, quoteBody({ dataAgeMs: ms })))
      await askForQuote(page, '1.5')
      await expect(page.getByText(`Data age: ${text} s`, { exact: true })).toBeVisible()
    }
    expect(api.quoteUrls).toHaveLength(ageCases.length)
  })

  // ------------------------------------------------------------- the error view (AC 4)

  const errorCases: [code: string, status: number, message: string][] = [
    ['AMOUNT_NOT_VALID', 400, 'Amount not valid.'],
    ['SAME_TOKEN', 400, 'Input and output token are the same.'],
    ['TOKEN_NOT_FOUND', 404, 'Token not found.'],
    ['NO_ROUTE_FOUND', 422, 'No route found between these tokens.'],
    ['NOT_ENOUGH_LIQUIDITY', 422, 'Not enough liquidity for this amount. A smaller amount may work.'],
    ['DATA_TOO_OLD', 503, 'Pool data is too old. Try again in a few seconds.'],
    ['INTERNAL_ERROR', 500, 'Internal error.'],
  ]
  errorCases.forEach(([code, status, message], index) => {
    test(`Q-044-${31 + index} SOLANADEXA-14 AC 4: ${code} shows only its message, with no route and no amount`, async ({ page }) => {
      const api = new FakeApi()
      await openQuotePage(page, api)
      await pickBoth(page, api)
      api.nextQuotes(errorAnswer(status, code, message))
      await askForQuote(page, '1.5')
      await expectOnlyResultText(page, message)
    })
  })

  // ------------------------------------------------------- no 8.1 answer (AC 9)

  const noAnswerCases: [id: string, what: string, answer: Answer][] = [
    ['Q-044-38', 'a network failure', 'network-failure'],
    ['Q-044-39', 'a proxy HTML page with HTTP 502', { status: 502, contentType: 'text/html', body: '<html><body><h1>502 Bad Gateway</h1></body></html>' }],
    ['Q-044-40', 'HTTP 200 with JSON that is not a quote body', json(200, '{"hello":"world"}')],
  ]
  for (const [id, what, answer] of noAnswerCases) {
    test(`${id} SOLANADEXA-14 AC 9: ${what} shows only "${NOT_LOADED}"`, async ({ page }) => {
      const api = new FakeApi()
      await openQuotePage(page, api)
      await pickBoth(page, api)
      api.nextQuotes(answer)
      await askForQuote(page, '1.5')
      await expectOnlyNotLoaded(page)
      await expect(page.locator('body')).not.toContainText('Bad Gateway')
      await expect(page.locator('body')).not.toContainText('hello')
    })
  }

  test('Q-044-41 SOLANADEXA-14 AC 9: the next readable successful answer replaces the fixed text with its quote', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await pickBoth(page, api)
    api.nextQuotes('network-failure', json(200, quoteBody()))
    await askForQuote(page, '1.5')
    await expectOnlyNotLoaded(page)
    await quoteButton(page).click()
    await expect(page.getByText('Input amount: 1.5', { exact: true })).toBeVisible()
    await expect(page.getByText(NOT_LOADED)).toHaveCount(0)
  })

  test('Q-044-42 SOLANADEXA-14 AC 9: the next readable error answer replaces the fixed text with the API message', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await pickBoth(page, api)
    api.nextQuotes('network-failure', errorAnswer(422, 'NO_ROUTE_FOUND', 'No route found between these tokens.'))
    await askForQuote(page, '1.5')
    await expectOnlyNotLoaded(page)
    await quoteButton(page).click()
    await expect(page.getByText('No route found between these tokens.', { exact: true })).toBeVisible()
    await expect(page.getByText(NOT_LOADED)).toHaveCount(0)
  })

  test('Q-044-43 SOLANADEXA-14 AC 9: a failed amount check replaces the fixed text with "Amount not valid." and makes no call', async ({ page }) => {
    const api = new FakeApi()
    await openQuotePage(page, api)
    await pickBoth(page, api)
    api.nextQuotes('network-failure')
    await askForQuote(page, '1.5')
    await expectOnlyNotLoaded(page)
    await askForQuote(page, '.')
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    await expect(page.getByText(NOT_LOADED)).toHaveCount(0)
    expect(api.quoteUrls).toHaveLength(1)
  })

  test('Q-044-44 SOLANADEXA-14 AC 9 (technical): an older answer that arrives after a newer one changes nothing', async ({ page }) => {
    const api = new FakeApi(true)
    await openQuotePage(page, api)
    await pickBoth(page, api)
    api.nextQuotes(json(200, quoteBody({ outAmount: '111111111', dataAgeMs: 1000 })), json(200, quoteBody({ outAmount: '999999999', dataAgeMs: 9000 })))
    await askForQuote(page, '1.5')
    await api.waitForQuoteCalls(1)
    await quoteButton(page).click()
    await api.waitForQuoteCalls(2)
    await api.release(1) // the newer answer
    await expect(page.getByRole('main').getByText('Data age: 9.0 s', { exact: true })).toBeVisible()
    await api.release(0) // the older answer
    await page.waitForTimeout(300)
    await expect(page.getByRole('main').getByText('Data age: 9.0 s', { exact: true })).toBeVisible()
    await expect(page.getByRole('main')).not.toContainText('Data age: 1.0 s')
  })

  test('Q-044-45 SOLANADEXA-14 AC 9 (technical): an older answer that arrives after a failed amount check changes nothing', async ({ page }) => {
    const api = new FakeApi(true)
    await openQuotePage(page, api)
    await pickBoth(page, api)
    api.nextQuotes(json(200, quoteBody()))
    await askForQuote(page, '1.5')
    await api.waitForQuoteCalls(1)
    await askForQuote(page, '.')
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    await api.release()
    await page.waitForTimeout(300)
    await expect(page.getByText(NOT_VALID, { exact: true })).toBeVisible()
    await expect(page.getByRole('main')).not.toContainText('Input amount:')
  })
})