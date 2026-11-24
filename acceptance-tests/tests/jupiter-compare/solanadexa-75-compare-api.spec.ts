import { APIRequestContext, expect, test } from '@playwright/test'
import { FakeJupiter } from './fake-jupiter'
import { CompareServiceHarness, CompareServiceInstance } from './service-with-qa-compare'

// QA acceptance tests for SOLANADEXA-75: GET /api/v1/compare (architecture.md 8.1, 8.5.2, 8.5.3; ADR-013,
// ADR-020; SOLANADEXA-15 AC 1 to 7).
//
// The service jar of a clean clone is started from outside with the normal Spring settings. QA's test-only
// plugin (qa-plugin/dexagg/app/qa075) adds a QA-only main class (Spring context, no indexer) and publishes QA's
// market snapshot; QA's own fake Jupiter answers /swap/v2/build on a local port. Every check goes over real
// HTTP. No product file of the clone is changed and the real Jupiter API is never called (CN-12).

const SOL = 'So11111111111111111111111111111111111111112'
const USDC = 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v'
const BONK = 'DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263'
const DIS_A = '6UBhdjmRQkeo7ZVa7nJk5MyfMNEKXGpsVW8zCUXJDG9k'
const DIS_C = '6UBhdjmRQkfbnmTniMj717cXdYHABuo835PziMwmNvnS'
const OLD_A = '6UBhdjszQNESPmobkedxXaioVVEZZ4wqcjZmwtBtum3L'
const OLD_B = '6UBhdjszQNEqjNni3wM8zTYEdaFytPRxtXCHCpu8VbMg'
const LIQ_A = '6UBhdjrCCv12BUdgWcaCn655oovMTRGJQN5ygtiUDkxN'
const LIQ_B = '6UBhdjrCCv1RX5cnouHPExtWwtwmnjkRg9iUwqRhobGi'
const ONE = '6UBhdjszg4vjoeHsW1FUiKgFmG337YSoJdBtjpYiQrSr'
const TWO = '6UBhdjvztpCK5VNtiusoeovnqZsuLfyQ6SZNgkqCQzsg'
/** A base58 address of the right shape that is not in QA's snapshot. */
const UNKNOWN = 'Unknown111111111111111111111111111111111111'
/** Jupiter may route through a token we do not index. */
const UNKNOWN_ROUTE = '6UBhdjuncjssQoYRfUtaW2QLDA6vCeD8hnjKMSmfAjGr'
/** Not a Solana address at all. */
const NOT_AN_ADDRESS = 'nope'

const TOKEN = {
  SOL: { mint: SOL, symbol: 'SOL', decimals: 9 },
  USDC: { mint: USDC, symbol: 'USDC', decimals: 6 },
  BONK: { mint: BONK, symbol: 'BONK', decimals: 5 },
}
const UNKNOWN_TOKEN = { mint: UNKNOWN, symbol: '', decimals: null }

const NOT_AVAILABLE_MESSAGE = 'Jupiter quote not available.'
const AMOUNT_NOT_VALID = { error: { code: 'AMOUNT_NOT_VALID', message: 'Amount not valid.' } }
const SAME_TOKEN = { error: { code: 'SAME_TOKEN', message: 'Input and output token are the same.' } }
const TOKEN_NOT_FOUND = { error: { code: 'TOKEN_NOT_FOUND', message: 'Token not found.' } }
const NO_ROUTE_FOUND = { error: { code: 'NO_ROUTE_FOUND', message: 'No route found between these tokens.' } }
const NOT_ENOUGH_LIQUIDITY = {
  error: { code: 'NOT_ENOUGH_LIQUIDITY', message: 'Not enough liquidity for this amount. A smaller amount may work.' },
}
const DATA_TOO_OLD = { error: { code: 'DATA_TOO_OLD', message: 'Pool data is too old. Try again in a few seconds.' } }

const KEY = 'QA-75-KEY'
const SECRET = 'QA-SECRET-75-KEY'

let harness: CompareServiceHarness
let fake: FakeJupiter
let service: CompareServiceInstance // FULL snapshot, no API key
let keyed: CompareServiceInstance // FULL snapshot, an API key
let toggle: CompareServiceInstance // snapshot B is published after our quote

test.describe.configure({ mode: 'serial' })

test.beforeAll(async () => {
  test.setTimeout(20 * 60 * 1000)
  fake = new FakeJupiter()
  await fake.start()
  // The answers of the fake, chosen by the amount of the request (see fake-jupiter.ts).
  fake.scenarios.set('99', { kind: 'quote', outAmount: '100' })
  fake.scenarios.set('100005', { kind: 'quote', outAmount: '100000' })
  fake.scenarios.set('1000050', { kind: 'quote', outAmount: '1000000' })
  fake.scenarios.set('999950', { kind: 'quote', outAmount: '1000000' })
  fake.scenarios.set('1000049', { kind: 'quote', outAmount: '1000000' })
  fake.scenarios.set('8001', { kind: 'quote', outAmount: '0' })
  fake.scenarios.set('5001', { kind: 'status', status: 500, body: '{"error":"QA scenario"}' })
  fake.scenarios.set('4291', { kind: 'status', status: 429, body: '{"error":"QA scenario"}' })
  fake.scenarios.set('6001', { kind: 'delay', delayMs: 6_000 })
  fake.scenarios.set('7771', { kind: 'raw', body: '<html>not a quote</html>' })
  fake.scenarios.set('9001', {
    kind: 'quote',
    steps: [{ label: 'Phoenix', ammKey: 'qa75-jup-pool-phoenix', bps: 5_000 }],
  })
  fake.scenarios.set('700', {
    kind: 'quote',
    steps: [
      { label: 'Raydium', ammKey: 'qa75-jup-pool-sol-usdc', inputMint: SOL, outputMint: USDC, inAmount: '700', outAmount: '700', bps: 10_000 },
      { label: 'Whirlpool', ammKey: 'qa75-jup-pool-usdc-bonk', inputMint: USDC, outputMint: BONK, inAmount: '700', outAmount: '700', bps: 10_000 },
    ],
  })
  fake.scenarios.set('3100', {
    kind: 'quote',
    steps: [
      { label: 'Raydium', ammKey: 'qa75-jup-pool-sol-route', inputMint: SOL, outputMint: UNKNOWN_ROUTE, inAmount: '3100', outAmount: '3100', bps: 10_000 },
      { label: 'Whirlpool', ammKey: 'qa75-jup-pool-route-usdc', inputMint: UNKNOWN_ROUTE, outputMint: USDC, inAmount: '3100', outAmount: '3100', bps: 10_000 },
    ],
  })

  harness = new CompareServiceHarness()
  service = await harness.start({ jupiterUrl: fake.url })
  keyed = await harness.start({ jupiterUrl: fake.url, extraArgs: [`--dexagg.jupiter.api-key=${KEY}`] })
  toggle = await harness.start({ jupiterUrl: fake.url, mode: 'TOGGLE' })
})

test.afterAll(() => {
  harness?.stop()
  fake?.close()
})

interface CompareAnswer {
  status: number
  type: string
  text: string
  json: any
}

/** The query of 8.5.3: three optional text parameters. `null` leaves the parameter out. */
function query(input: string | null, output: string | null, amount: string | null): string {
  const parts: string[] = []
  if (input !== null) parts.push(`inputMint=${encodeURIComponent(input)}`)
  if (output !== null) parts.push(`outputMint=${encodeURIComponent(output)}`)
  if (amount !== null) parts.push(`amount=${encodeURIComponent(amount)}`)
  return parts.length === 0 ? '' : `?${parts.join('&')}`
}

async function compare(
  request: APIRequestContext,
  base: string,
  input: string | null,
  output: string | null,
  amount: string | null,
): Promise<CompareAnswer> {
  const response = await request.get(`${base}/api/v1/compare${query(input, output, amount)}`)
  const text = await response.text()
  let json: any
  try {
    json = JSON.parse(text)
  } catch {
    json = undefined
  }
  return { status: response.status(), type: response.headers()['content-type'] ?? '', text, json }
}

/** Every key of a JSON value, at any depth. */
function collectKeys(value: unknown): string[] {
  if (Array.isArray(value)) return value.flatMap(collectKeys)
  if (value !== null && typeof value === 'object') {
    return Object.entries(value as Record<string, unknown>).flatMap(([key, child]) => [key, ...collectKeys(child)])
  }
  return []
}

test.describe('SOLANADEXA-75 comparison endpoint from the outside', () => {
  test('Q-075-1 F-15 AC 1 a comparison answers our quote, Jupiter quote, and the difference for one pair and amount', async ({
    request,
  }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '1500000')
    expect(r.status).toBe(200)
    expect(r.type).toMatch(/^application\/json/)
    expect(Object.keys(r.json).sort()).toStrictEqual(['difference', 'jupiter', 'ours'])

    expect(r.json.ours.error).toBeNull()
    const quote = r.json.ours.quote
    expect(quote.inputToken).toStrictEqual(TOKEN.SOL)
    expect(quote.outputToken).toStrictEqual(TOKEN.USDC)
    expect(quote.inAmount).toBe('1500000')
    expect(quote.outAmount).toBe('1500000')
    expect(Number.isInteger(quote.dataAgeMs)).toBe(true)
    expect(quote.dataAgeMs).toBeGreaterThanOrEqual(0)
    expect(quote.route).toStrictEqual([
      {
        dex: 'QA DEX',
        pool: 'qa75-pool-sol-usdc',
        input: TOKEN.SOL,
        output: TOKEN.USDC,
        inAmount: '1500000',
        outAmount: '1500000',
      },
    ])

    expect(r.json.jupiter).toStrictEqual({
      name: 'Jupiter Metis',
      available: true,
      message: null,
      inAmount: '1500000',
      outAmount: '1500000',
      route: [
        {
          dex: 'Whirlpool',
          pool: 'qa75-jup-pool-1',
          input: TOKEN.SOL,
          output: TOKEN.USDC,
          inAmount: '1500000',
          outAmount: '1500000',
          bps: 10_000,
        },
      ],
      limits: { fr1DexesOnly: 'APPLIED', noSplitRoutes: 'APPLIED' },
    })
    expect(r.json.difference).toBe('0.00 %')
  })

  test('Q-075-2 F-15 AC 2 both routes have hops, both amounts are shown, and the name is Jupiter Metis', async ({
    request,
  }) => {
    const r = await compare(request, service.baseUrl, SOL, BONK, '700')
    expect(r.status).toBe(200)
    expect(r.json.jupiter.name).toBe('Jupiter Metis')
    expect(r.json.ours.quote.inAmount).toBe('700')
    expect(r.json.ours.quote.outAmount).toBe('700')
    expect(r.json.ours.quote.route).toStrictEqual([
      { dex: 'QA DEX', pool: 'qa75-pool-sol-usdc', input: TOKEN.SOL, output: TOKEN.USDC, inAmount: '700', outAmount: '700' },
      { dex: 'QA DEX', pool: 'qa75-pool-usdc-bonk', input: TOKEN.USDC, output: TOKEN.BONK, inAmount: '700', outAmount: '700' },
    ])
    expect(r.json.jupiter.inAmount).toBe('700')
    expect(r.json.jupiter.outAmount).toBe('700')
    expect(r.json.jupiter.route).toStrictEqual([
      {
        dex: 'Raydium',
        pool: 'qa75-jup-pool-sol-usdc',
        input: TOKEN.SOL,
        output: TOKEN.USDC,
        inAmount: '700',
        outAmount: '700',
        bps: 10_000,
      },
      {
        dex: 'Whirlpool',
        pool: 'qa75-jup-pool-usdc-bonk',
        input: TOKEN.USDC,
        output: TOKEN.BONK,
        inAmount: '700',
        outAmount: '700',
        bps: 10_000,
      },
    ])
    expect(r.json.difference).toBe('0.00 %')
  })

  test('Q-075-3 F-15 AC 2 difference -1.00 % when ours is 99 and Jupiter 100', async ({ request }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '99')
    expect(r.status).toBe(200)
    expect(r.json.ours.quote.outAmount).toBe('99')
    expect(r.json.jupiter.outAmount).toBe('100')
    expect(r.json.difference).toBe('-1.00 %')
  })

  test('Q-075-4 F-15 AC 2 difference +0.01 % when ours is 100005 and Jupiter 100000', async ({ request }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '100005')
    expect(r.status).toBe(200)
    expect(r.json.difference).toBe('+0.01 %')
  })

  test('Q-075-5 F-15 AC 2 difference 0.00 % when the two outputs are equal', async ({ request }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '100000')
    expect(r.status).toBe(200)
    expect(r.json.ours.quote.outAmount).toBe('100000')
    expect(r.json.jupiter.outAmount).toBe('100000')
    expect(r.json.difference).toBe('0.00 %')
  })

  test('Q-075-6 F-15 AC 2 difference +0.01 % at exactly 0.005 (ours 1000050, Jupiter 1000000)', async ({ request }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '1000050')
    expect(r.status).toBe(200)
    expect(r.json.difference).toBe('+0.01 %')
  })

  test('Q-075-7 F-15 AC 2 difference -0.01 % at exactly -0.005 (ours 999950, Jupiter 1000000)', async ({ request }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '999950')
    expect(r.status).toBe(200)
    expect(r.json.difference).toBe('-0.01 %')
  })

  test('Q-075-8 F-15 AC 2 difference 0.00 % when the value just rounds to zero (ours 1000049, Jupiter 1000000)', async ({
    request,
  }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '1000049')
    expect(r.status).toBe(200)
    expect(r.json.difference).toBe('0.00 %')
  })

  test('Q-075-9 F-15 AC 2 no difference when our quote is refused', async ({ request }) => {
    const r = await compare(request, service.baseUrl, OLD_A, OLD_B, '7')
    expect(r.status).toBe(200)
    expect(r.json.ours.quote).toBeNull()
    expect(r.json.ours.error).toStrictEqual(DATA_TOO_OLD.error)
    expect(r.json.jupiter.available).toBe(true)
    expect(r.json.difference).toBeNull()
  })

  test('Q-075-10 F-15 AC 2 no difference when Jupiter is not available', async ({ request }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '5001')
    expect(r.status).toBe(200)
    expect(r.json.ours.quote).not.toBeNull()
    expect(r.json.jupiter.available).toBe(false)
    expect(r.json.difference).toBeNull()
  })

  test('Q-075-11 F-15 AC 2 no difference when Jupiter output is 0', async ({ request }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '8001')
    expect(r.status).toBe(200)
    expect(r.json.jupiter.available).toBe(true)
    expect(r.json.jupiter.outAmount).toBe('0')
    expect(r.json.difference).toBeNull()
  })

  test('Q-075-12 F-15 AC 3 limits both APPLIED for a fast one-hop FR-1 route with no split', async ({ request }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '1500000')
    expect(r.status).toBe(200)
    expect(r.json.jupiter.limits).toStrictEqual({ fr1DexesOnly: 'APPLIED', noSplitRoutes: 'APPLIED' })
  })

  test('Q-075-13 F-15 AC 3 a route outside FR-1 DEXes and with a split gives NOT_APPLIED, and the quote stays', async ({
    request,
  }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '9001')
    expect(r.status).toBe(200)
    expect(r.json.jupiter.available).toBe(true)
    expect(r.json.jupiter.route).toHaveLength(1)
    expect(r.json.jupiter.route[0].dex).toBe('Phoenix')
    expect(r.json.jupiter.limits).toStrictEqual({ fr1DexesOnly: 'NOT_APPLIED', noSplitRoutes: 'NOT_APPLIED' })
    expect(r.json.ours.quote).not.toBeNull()
  })

  test('Q-075-14 F-15 AC 3 not available gives limits null and no amounts or route', async ({ request }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '7771')
    expect(r.status).toBe(200)
    expect(r.json.jupiter).toStrictEqual({
      name: 'Jupiter Metis',
      available: false,
      message: NOT_AVAILABLE_MESSAGE,
      inAmount: null,
      outAmount: null,
      route: null,
      limits: null,
    })
    expect(r.json.difference).toBeNull()
  })

  test('Q-075-15 F-15 AC 4 the answer has no pass, fail, or verdict field anywhere', async ({ request }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '1500000')
    expect(r.status).toBe(200)
    const keys = collectKeys(r.json)
    expect(keys.filter((key) => /pass|fail|verdict/i.test(key))).toStrictEqual([])
    expect(r.text).not.toMatch(/"(pass|fail|verdict)[^"]*"\s*:/i)
  })

  test('Q-075-16 F-15 AC 5 a Jupiter 500 gives our quote, available false, the message, and no reason', async ({
    request,
  }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '5001')
    expect(r.status).toBe(200)
    expect(r.json.ours.quote).not.toBeNull()
    expect(r.json.ours.error).toBeNull()
    expect(r.json.jupiter).toStrictEqual({
      name: 'Jupiter Metis',
      available: false,
      message: NOT_AVAILABLE_MESSAGE,
      inAmount: null,
      outAmount: null,
      route: null,
      limits: null,
    })
    expect(r.json.difference).toBeNull()
  })

  test('Q-075-17 F-15 AC 5 a Jupiter 429 gives the same not-available part', async ({ request }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '4291')
    expect(r.status).toBe(200)
    expect(r.json.ours.quote).not.toBeNull()
    expect(r.json.jupiter).toStrictEqual({
      name: 'Jupiter Metis',
      available: false,
      message: NOT_AVAILABLE_MESSAGE,
      inAmount: null,
      outAmount: null,
      route: null,
      limits: null,
    })
    expect(r.json.difference).toBeNull()
  })

  test('Q-075-18 F-15 AC 5 no answer within 5 seconds gives the same not-available part', async ({ request }) => {
    const started = Date.now()
    const r = await compare(request, service.baseUrl, SOL, USDC, '6001')
    const elapsed = Date.now() - started
    expect(r.status).toBe(200)
    expect(r.json.ours.quote).not.toBeNull()
    expect(r.json.jupiter).toStrictEqual({
      name: 'Jupiter Metis',
      available: false,
      message: NOT_AVAILABLE_MESSAGE,
      inAmount: null,
      outAmount: null,
      route: null,
      limits: null,
    })
    expect(r.json.difference).toBeNull()
    // The fake waits 6 s; the service stops waiting at 5 s (PD-25).
    expect(elapsed).toBeGreaterThanOrEqual(4_000)
    expect(elapsed).toBeLessThan(15_000)
  })

  test('Q-075-19 F-15 AC 5 a body that cannot be read gives the same not-available part', async ({ request }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '7771')
    expect(r.status).toBe(200)
    expect(r.json.ours.quote).not.toBeNull()
    expect(r.json.jupiter).toStrictEqual({
      name: 'Jupiter Metis',
      available: false,
      message: NOT_AVAILABLE_MESSAGE,
      inAmount: null,
      outAmount: null,
      route: null,
      limits: null,
    })
    expect(r.json.difference).toBeNull()
  })

  test('Q-075-20 F-15 AC 6 8.1 an amount that is not 1 to 30 digits gives 400 AMOUNT_NOT_VALID and no Jupiter request', async ({
    request,
  }) => {
    const texts: Array<string | null> = ['abc', null, '1'.repeat(31), '+1', '1.5', ' 1', '']
    for (const amount of texts) {
      const before = fake.count()
      const r = await compare(request, service.baseUrl, SOL, USDC, amount)
      expect(r.status, `amount=${JSON.stringify(amount)}`).toBe(400)
      expect(r.json, `amount=${JSON.stringify(amount)}`).toStrictEqual(AMOUNT_NOT_VALID)
      expect(fake.count(), `no Jupiter request for amount=${JSON.stringify(amount)}`).toBe(before)
    }
  })

  test('Q-075-21 F-15 AC 6 an amount of 0 gives 400 AMOUNT_NOT_VALID and no Jupiter request', async ({ request }) => {
    const before = fake.count()
    const r = await compare(request, service.baseUrl, SOL, USDC, '0')
    expect(r.status).toBe(400)
    expect(r.json).toStrictEqual(AMOUNT_NOT_VALID)
    expect(fake.count()).toBe(before)
  })

  test('Q-075-22 F-15 AC 6 the same input and output token gives 400 SAME_TOKEN and no Jupiter request', async ({
    request,
  }) => {
    const before = fake.count()
    const r = await compare(request, service.baseUrl, SOL, SOL, '9')
    expect(r.status).toBe(400)
    expect(r.json).toStrictEqual(SAME_TOKEN)
    expect(fake.count()).toBe(before)
  })

  test('Q-075-23 F-15 AC 6 an unknown token gives 200 with ours.error TOKEN_NOT_FOUND and Jupiter quote', async ({
    request,
  }) => {
    const r = await compare(request, service.baseUrl, UNKNOWN, USDC, '5')
    expect(r.status).toBe(200)
    expect(r.json.ours.quote).toBeNull()
    expect(r.json.ours.error).toStrictEqual(TOKEN_NOT_FOUND.error)
    expect(r.json.jupiter.available).toBe(true)
    expect(r.json.jupiter.route[0].input).toStrictEqual(UNKNOWN_TOKEN)
    expect(r.json.difference).toBeNull()
  })

  test('Q-075-24 F-15 AC 6 no route gives 200 with ours.error NO_ROUTE_FOUND and Jupiter quote', async ({ request }) => {
    const r = await compare(request, service.baseUrl, DIS_A, DIS_C, '6')
    expect(r.status).toBe(200)
    expect(r.json.ours.quote).toBeNull()
    expect(r.json.ours.error).toStrictEqual(NO_ROUTE_FOUND.error)
    expect(r.json.jupiter.available).toBe(true)
    expect(r.json.difference).toBeNull()
  })

  test('Q-075-25 F-15 AC 6 too-old pool data gives 200 with ours.error DATA_TOO_OLD and Jupiter quote', async ({
    request,
  }) => {
    const r = await compare(request, service.baseUrl, OLD_A, OLD_B, '7')
    expect(r.status).toBe(200)
    expect(r.json.ours.quote).toBeNull()
    expect(r.json.ours.error).toStrictEqual(DATA_TOO_OLD.error)
    expect(r.json.jupiter.available).toBe(true)
    expect(r.json.difference).toBeNull()
  })

  test('Q-075-26 F-15 AC 6 not enough liquidity gives 200 with ours.error NOT_ENOUGH_LIQUIDITY and Jupiter quote', async ({
    request,
  }) => {
    const r = await compare(request, service.baseUrl, LIQ_A, LIQ_B, '8')
    expect(r.status).toBe(200)
    expect(r.json.ours.quote).toBeNull()
    expect(r.json.ours.error).toStrictEqual(NOT_ENOUGH_LIQUIDITY.error)
    expect(r.json.jupiter.available).toBe(true)
    expect(r.json.difference).toBeNull()
  })

  test('Q-075-27 F-15 AC 7 the body holds the page fields, no quick-search line, and ours.quote equals /quote', async ({
    request,
  }) => {
    const comparison = await compare(request, service.baseUrl, SOL, USDC, '1500001')
    expect(comparison.status).toBe(200)
    const keys = collectKeys(comparison.json)
    expect(keys.filter((key) => /quick|search/i.test(key))).toStrictEqual([])
    expect(Object.keys(comparison.json.ours.quote).sort()).toStrictEqual(
      ['dataAgeMs', 'inAmount', 'inputToken', 'outAmount', 'outputToken', 'route'].sort(),
    )
    expect(Object.keys(comparison.json.jupiter).sort()).toStrictEqual(
      ['available', 'inAmount', 'limits', 'message', 'name', 'outAmount', 'route'].sort(),
    )
    // The quote endpoint gives the same 8.3 body for the same parameters.
    const quoteResponse = await request.get(
      `${service.baseUrl}/api/v1/quote?inputMint=${SOL}&outputMint=${USDC}&amount=1500001`,
    )
    expect(quoteResponse.status()).toBe(200)
    const quote = await quoteResponse.json()
    const oursWithoutDataAge = { ...comparison.json.ours.quote, dataAgeMs: undefined }
    expect({ ...quote, dataAgeMs: undefined }).toStrictEqual(oursWithoutDataAge)
  })

  test('Q-075-28 Technical a start with a bad Jupiter base-url stops, names the setting, and never shows the key', async () => {
    const result = await harness.startExpectingStop([
      '--dexagg.jupiter.base-url=not-an-address',
      `--dexagg.jupiter.api-key=${SECRET}`,
    ])
    expect(result.code, result.output.slice(-3000)).not.toBe(0)
    expect(result.output).toContain('dexagg.jupiter.base-url')
    expect(result.output.includes(SECRET), 'the key is never in the start message').toBe(false)
    expect(result.output, 'no stack trace').not.toMatch(/^\s+at [\w.$]+\(/m)
    expect(result.output).not.toMatch(/Started \S+ in /)
  })

  test('Q-075-29 Technical a start with a bad Jupiter taker stops, names the setting, and never shows the key', async () => {
    const result = await harness.startExpectingStop([
      '--dexagg.jupiter.taker=not-a-solana-address',
      `--dexagg.jupiter.api-key=${SECRET}`,
    ])
    expect(result.code, result.output.slice(-3000)).not.toBe(0)
    expect(result.output).toContain('dexagg.jupiter.taker')
    expect(result.output.includes(SECRET), 'the key is never in the start message').toBe(false)
    expect(result.output, 'no stack trace').not.toMatch(/^\s+at [\w.$]+\(/m)
    expect(result.output).not.toMatch(/Started \S+ in /)
  })

  test('Q-075-30 Technical a key is sent as x-api-key when set, and no header is sent when it is empty', async ({
    request,
  }) => {
    const withKey = await compare(request, keyed.baseUrl, SOL, USDC, '4242')
    expect(withKey.status).toBe(200)
    const keyedRequest = fake.requests.find((entry) => entry.query.amount === '4242')
    expect(keyedRequest?.headers['x-api-key']).toBe(KEY)
    expect(keyed.output().includes(KEY), 'the key is never in the service output').toBe(false)

    const withoutKey = await compare(request, service.baseUrl, SOL, USDC, '4243')
    expect(withoutKey.status).toBe(200)
    const plainRequest = fake.requests.find((entry) => entry.query.amount === '4243')
    expect(plainRequest).toBeDefined()
    expect(plainRequest?.headers['x-api-key']).toBeUndefined()
  })

  test('Q-075-31 Technical a missing mint gives ours TOKEN_NOT_FOUND, Jupiter not available, and no request', async ({
    request,
  }) => {
    const before = fake.count()
    const r = await compare(request, service.baseUrl, null, USDC, '5500')
    expect(r.status).toBe(200)
    expect(r.json.ours.quote).toBeNull()
    expect(r.json.ours.error).toStrictEqual(TOKEN_NOT_FOUND.error)
    expect(r.json.jupiter).toStrictEqual({
      name: 'Jupiter Metis',
      available: false,
      message: NOT_AVAILABLE_MESSAGE,
      inAmount: null,
      outAmount: null,
      route: null,
      limits: null,
    })
    expect(fake.count()).toBe(before)
  })

  test('Q-075-32 Technical an invalid mint gives ours TOKEN_NOT_FOUND, Jupiter not available, and no request', async ({
    request,
  }) => {
    const before = fake.count()
    const r = await compare(request, service.baseUrl, NOT_AN_ADDRESS, USDC, '5501')
    expect(r.status).toBe(200)
    expect(r.json.ours.quote).toBeNull()
    expect(r.json.ours.error).toStrictEqual(TOKEN_NOT_FOUND.error)
    expect(r.json.jupiter).toStrictEqual({
      name: 'Jupiter Metis',
      available: false,
      message: NOT_AVAILABLE_MESSAGE,
      inAmount: null,
      outAmount: null,
      route: null,
      limits: null,
    })
    expect(fake.count()).toBe(before)
  })

  test('Q-075-33 8.5.3 a Jupiter route token we do not know gets an empty symbol and null decimals', async ({
    request,
  }) => {
    const r = await compare(request, service.baseUrl, SOL, USDC, '3100')
    expect(r.status).toBe(200)
    expect(r.json.jupiter.available).toBe(true)
    expect(r.json.jupiter.route).toHaveLength(2)
    expect(r.json.jupiter.route[0].output).toStrictEqual({ mint: UNKNOWN_ROUTE, symbol: '', decimals: null })
    expect(r.json.jupiter.route[1].input).toStrictEqual({ mint: UNKNOWN_ROUTE, symbol: '', decimals: null })
    expect(r.json.jupiter.route[0].input).toStrictEqual(TOKEN.SOL)
    expect(r.json.jupiter.route[1].output).toStrictEqual(TOKEN.USDC)
  })

  test('Q-075-34 Technical CN-12 a comparison writes no log line at INFO or higher with its numbers', async ({
    request,
  }) => {
    const before = service.output().length
    for (const amount of ['7331', '7332', '7333']) {
      const r = await compare(request, service.baseUrl, SOL, USDC, amount)
      expect(r.status).toBe(200)
    }
    await new Promise((done) => setTimeout(done, 300))
    const fresh = service.output().slice(before)
    for (const amount of ['7331', '7332', '7333']) {
      expect(fresh.includes(amount), `no log line with the amount ${amount}`).toBe(false)
    }
    const noisy = fresh
      .split('\n')
      .filter((line) => /\b(INFO|WARN|ERROR)\b/.test(line) && /compar|jupiter/i.test(line))
    expect(noisy, 'no INFO or higher line about a comparison').toStrictEqual([])
  })

  test('Q-075-35 Technical ADR-020 ours.quote does not change when a newer snapshot is current after our quote', async ({
    request,
  }) => {
    const r = await compare(request, toggle.baseUrl, ONE, TWO, '1234')
    expect(r.status).toBe(200)
    // Our quote comes from snapshot A, which the quote read (ADR-020).
    expect(r.json.ours.quote.inputToken).toStrictEqual({ mint: ONE, symbol: 'ONE-A', decimals: 9 })
    expect(r.json.ours.quote.outputToken).toStrictEqual({ mint: TWO, symbol: 'TWO-A', decimals: 6 })
    expect(r.json.ours.quote.route[0].pool).toBe('qa75-pool-a')
    // Jupiter's route tokens come from the current snapshot, which is B (newer, as 8.5.3 allows).
    expect(r.json.jupiter.route[0].input).toStrictEqual({ mint: ONE, symbol: 'ONE-B', decimals: 4 })
    expect(r.json.jupiter.route[0].output).toStrictEqual({ mint: TWO, symbol: 'TWO-B', decimals: 2 })
  })
})
