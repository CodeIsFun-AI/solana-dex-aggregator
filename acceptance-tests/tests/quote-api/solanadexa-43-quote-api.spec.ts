import { APIRequestContext, expect, test } from '@playwright/test'
import { join } from 'node:path'
import { QuoteServiceHarness, QuoteServiceInstance } from './service-with-qa-quote'

// QA acceptance tests for SOLANADEXA-43: GET /api/v1/quote (architecture.md 2.3, 5.7, 8.1, 8.3; ADR-020).
// The service jar of a clean clone is started from outside with the normal Spring settings. QA's test-only
// class (qa-plugin/dexagg/app/qa043) is added to the class path; it publishes QA's market snapshot into the
// MarketStore bean and, for the one-snapshot cases, publishes a later snapshot when the quote asks for the
// time. Every check goes over real HTTP. No product file of the clone is changed.

const PLUGIN = join(__dirname, 'qa-plugin', 'dexagg', 'app', 'qa043', 'Qa043Setup.java')

// Mints and pools of qa-plugin/dexagg/app/qa043/Qa043Setup.java.
const SOL = 'So11111111111111111111111111111111111111112'
const USDC = 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v'
const BONK = 'DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263'
const DIS_A = 'DisA1111111111111111111111111111111111111'
const DIS_C = 'DisC1111111111111111111111111111111111111'
const OLD_A = 'OldA1111111111111111111111111111111111111'
const OLD_B = 'OldB1111111111111111111111111111111111111'
const LIQ_A = 'LiqA1111111111111111111111111111111111111'
const LIQ_B = 'LiqB1111111111111111111111111111111111111'
const ONE = 'One1111111111111111111111111111111111111'
const TWO = 'Two1111111111111111111111111111111111111'
const UNKNOWN = 'Unknown111111111111111111111111111111111111'

const TOKEN = {
  SOL: { mint: SOL, symbol: 'SOL', decimals: 9 },
  USDC: { mint: USDC, symbol: 'USDC', decimals: 6 },
  BONK: { mint: BONK, symbol: 'BONK', decimals: 5 },
}
const ONE_A = { mint: ONE, symbol: 'ONE-A', decimals: 9 }
const TWO_A = { mint: TWO, symbol: 'TWO-A', decimals: 6 }
const ONE_B = { mint: ONE, symbol: 'ONE-B', decimals: 4 }
const TWO_B = { mint: TWO, symbol: 'TWO-B', decimals: 2 }

const AMOUNT_NOT_VALID = { error: { code: 'AMOUNT_NOT_VALID', message: 'Amount not valid.' } }
const SAME_TOKEN = { error: { code: 'SAME_TOKEN', message: 'Input and output token are the same.' } }
const TOKEN_NOT_FOUND = { error: { code: 'TOKEN_NOT_FOUND', message: 'Token not found.' } }
const NO_ROUTE_FOUND = { error: { code: 'NO_ROUTE_FOUND', message: 'No route found between these tokens.' } }
const NOT_ENOUGH_LIQUIDITY = {
  error: { code: 'NOT_ENOUGH_LIQUIDITY', message: 'Not enough liquidity for this amount. A smaller amount may work.' },
}
const DATA_TOO_OLD = { error: { code: 'DATA_TOO_OLD', message: 'Pool data is too old. Try again in a few seconds.' } }

const FRESHNESS_LIMIT_MS = 10_000 // dexagg.indexing.freshness-limit default (architecture.md 3.1)

let harness: QuoteServiceHarness
let service: QuoteServiceInstance // FULL fixtures, default hop limit (3)
let hopOne: QuoteServiceInstance // FULL fixtures, dexagg.routing.hop-limit=1
let gap: QuoteServiceInstance // a later, empty snapshot is published when the quote asks for the time
let toggle: QuoteServiceInstance // the later snapshot is the other one of two pair snapshots

test.describe.configure({ mode: 'serial' })

test.beforeAll(async () => {
  test.setTimeout(20 * 60 * 1000)
  harness = new QuoteServiceHarness(PLUGIN)
  service = await harness.start({ mode: 'FULL' })
  hopOne = await harness.start({ mode: 'FULL', extraArgs: ['--dexagg.routing.hop-limit=1'] })
  gap = await harness.start({ mode: 'GAP' })
  toggle = await harness.start({ mode: 'TOGGLE' })
})

test.afterAll(() => harness?.stop())

interface QuoteAnswer {
  status: number
  type: string
  text: string
  json: any
}

async function quote(request: APIRequestContext, base: string, rawQuery: string): Promise<QuoteAnswer> {
  const response = await request.get(`${base}/api/v1/quote${rawQuery}`)
  const text = await response.text()
  let json: any
  try {
    json = JSON.parse(text)
  } catch {
    json = undefined
  }
  return { status: response.status(), type: response.headers()['content-type'] ?? '', text, json }
}

/** The query of 8.3: three optional text parameters. `null` leaves the parameter out. */
function query(input: string | null, output: string | null, amount: string | null): string {
  const parts: string[] = []
  if (input !== null) parts.push(`inputMint=${encodeURIComponent(input)}`)
  if (output !== null) parts.push(`outputMint=${encodeURIComponent(output)}`)
  if (amount !== null) parts.push(`amount=${encodeURIComponent(amount)}`)
  return parts.length === 0 ? '' : `?${parts.join('&')}`
}

test.describe('SOLANADEXA-43 quote endpoint from the outside', () => {
  test('Q-043-1 AC 3: with hop-limit 1 a two-hop-only pair gives NO_ROUTE_FOUND, a direct pair gives a route', async ({
    request,
  }) => {
    const twoHop = await quote(request, hopOne.baseUrl, query(SOL, BONK, '1000000'))
    expect(twoHop.status).toBe(422)
    expect(twoHop.type).toMatch(/^application\/json/)
    expect(twoHop.json).toStrictEqual(NO_ROUTE_FOUND)

    const direct = await quote(request, hopOne.baseUrl, query(SOL, USDC, '1000000'))
    expect(direct.status).toBe(200)
    expect(direct.json.route).toHaveLength(1)
    expect(direct.json.route[0].pool).toBe('qa-pool-sol-usdc')
  })

  test('Q-043-2 AC 3: with the default hop limit of 3 the same two-hop-only pair gives a two-hop route', async ({
    request,
  }) => {
    const r = await quote(request, service.baseUrl, query(SOL, BONK, '1000000'))
    expect(r.status).toBe(200)
    expect(r.json.route).toStrictEqual([
      {
        dex: 'QA DEX',
        pool: 'qa-pool-sol-usdc',
        input: TOKEN.SOL,
        output: TOKEN.USDC,
        inAmount: '1000000',
        outAmount: '1000000',
      },
      {
        dex: 'QA DEX',
        pool: 'qa-pool-usdc-bonk',
        input: TOKEN.USDC,
        output: TOKEN.BONK,
        inAmount: '1000000',
        outAmount: '1000000',
      },
    ])
    expect(r.json.inputToken).toStrictEqual(TOKEN.SOL)
    expect(r.json.outputToken).toStrictEqual(TOKEN.BONK)
  })

  test('Q-043-3 AC 5: every success answer has dataAgeMs, the age of the oldest pool, within the freshness limit', async ({
    request,
  }) => {
    // The direct pool is about 2 s old, the second pool of the two-hop route about 8 s, both fresh.
    const oneHop = await quote(request, service.baseUrl, query(SOL, USDC, '1500000000'))
    expect(oneHop.status).toBe(200)
    const twoHop = await quote(request, service.baseUrl, query(SOL, BONK, '1000000'))
    expect(twoHop.status).toBe(200)
    for (const r of [oneHop, twoHop]) {
      expect(typeof r.json.dataAgeMs).toBe('number')
      expect(Number.isInteger(r.json.dataAgeMs)).toBe(true)
      expect(r.json.dataAgeMs).toBeGreaterThanOrEqual(0)
      expect(r.json.dataAgeMs).toBeLessThanOrEqual(FRESHNESS_LIMIT_MS)
    }
    expect(oneHop.json.dataAgeMs).toBeGreaterThanOrEqual(1_500)
    expect(oneHop.json.dataAgeMs).toBeLessThanOrEqual(4_000)
    // The route age is the largest age of its pools: it shows the 8 s pool, not the 2 s pool.
    expect(twoHop.json.dataAgeMs).toBeGreaterThanOrEqual(7_000)
  })

  test('Q-043-4 8.3 exact success body: the documented fields, amounts as digit strings, one hop', async ({ request }) => {
    const r = await quote(request, service.baseUrl, query(SOL, USDC, '1500000000'))
    expect(r.status).toBe(200)
    expect(r.type).toMatch(/^application\/json/)
    const { dataAgeMs, ...body } = r.json
    expect(body).toStrictEqual({
      inputToken: TOKEN.SOL,
      outputToken: TOKEN.USDC,
      inAmount: '1500000000',
      outAmount: '1500000000',
      route: [
        {
          dex: 'QA DEX',
          pool: 'qa-pool-sol-usdc',
          input: TOKEN.SOL,
          output: TOKEN.USDC,
          inAmount: '1500000000',
          outAmount: '1500000000',
        },
      ],
    })
    expect(Object.keys(body)).toEqual(['inputToken', 'outputToken', 'inAmount', 'outAmount', 'route'])
    expect(Object.keys(r.json.route[0])).toEqual(['dex', 'pool', 'input', 'output', 'inAmount', 'outAmount'])
    expect(/^[0-9]+$/.test(body.inAmount)).toBe(true)
    expect(/^[0-9]+$/.test(body.outAmount)).toBe(true)
  })

  test('Q-043-5 FX-5: no price field and no inner details in a success answer', async ({ request }) => {
    const r = await quote(request, service.baseUrl, query(SOL, BONK, '1000000'))
    expect(r.status).toBe(200)
    expect(r.text).not.toMatch(/price/i)
    expect(r.text).not.toMatch(/Exception|java\.|kotlin\.|dexagg\.|springframework|\bat [\w.$]+\(/)
    for (const token of [r.json.inputToken, r.json.outputToken, ...r.json.route.flatMap((hop: any) => [hop.input, hop.output])]) {
      expect(Object.keys(token)).toEqual(['mint', 'symbol', 'decimals'])
    }
  })

  test('Q-043-6 AC 6 data too old: only old pools on the path give 503 DATA_TOO_OLD', async ({ request }) => {
    const r = await quote(request, service.baseUrl, query(OLD_A, OLD_B, '1000'))
    expect(r.status).toBe(503)
    expect(r.json).toStrictEqual(DATA_TOO_OLD)
  })

  test('Q-043-7 AC 6 no route: tokens that no path joins within the hop limit give 422 NO_ROUTE_FOUND', async ({
    request,
  }) => {
    const r = await quote(request, service.baseUrl, query(DIS_A, DIS_C, '1000'))
    expect(r.status).toBe(422)
    expect(r.json).toStrictEqual(NO_ROUTE_FOUND)
  })

  test('Q-043-8 AC 6 not enough liquidity: a fresh pool that cannot take the amount gives 422', async ({ request }) => {
    const r = await quote(request, service.baseUrl, query(LIQ_A, LIQ_B, '1000'))
    expect(r.status).toBe(422)
    expect(r.json).toStrictEqual(NOT_ENOUGH_LIQUIDITY)
  })

  test('Q-043-9 AC 6 amount not valid: zero, negative, not a number, a dot, and too large', async ({ request }) => {
    const badAmounts = ['0', '-5', 'abc', '1.5', '1'.repeat(31), '9'.repeat(30), '18446744073709551616']
    for (const amount of badAmounts) {
      const r = await quote(request, service.baseUrl, query(SOL, USDC, amount))
      expect(r.status, amount).toBe(400)
      expect(r.type, amount).toMatch(/^application\/json/)
      expect(r.json, amount).toStrictEqual(AMOUNT_NOT_VALID)
    }
    // The largest amount of the chain is accepted (the boundary of the "too large" row).
    const max = await quote(request, service.baseUrl, query(SOL, USDC, '18446744073709551615'))
    expect(max.status).toBe(200)
    expect(max.json.inAmount).toBe('18446744073709551615')
    expect(max.json.outAmount).toBe('18446744073709551615')
  })

  test('Q-043-10 AC 6 same token: the same known token twice gives 400 SAME_TOKEN', async ({ request }) => {
    const r = await quote(request, service.baseUrl, query(SOL, SOL, '1000'))
    expect(r.status).toBe(400)
    expect(r.json).toStrictEqual(SAME_TOKEN)
  })

  test('Q-043-11 AC 6 token not found: an unknown input or output address gives 404 TOKEN_NOT_FOUND', async ({
    request,
  }) => {
    for (const q of [query(UNKNOWN, USDC, '1000'), query(SOL, UNKNOWN, '1000')]) {
      const r = await quote(request, service.baseUrl, q)
      expect(r.status, q).toBe(404)
      expect(r.json, q).toStrictEqual(TOKEN_NOT_FOUND)
    }
  })

  test('Q-043-12 8.3: a missing inputMint or outputMint gives 404 TOKEN_NOT_FOUND', async ({ request }) => {
    for (const q of [query(null, USDC, '1000'), query(SOL, null, '1000'), query(null, null, '1000')]) {
      const r = await quote(request, service.baseUrl, q)
      expect(r.status, q).toBe(404)
      expect(r.json, q).toStrictEqual(TOKEN_NOT_FOUND)
    }
  })

  test('Q-043-13 AC 7: there is no exact output parameter; swapMode and other unknown parameters are ignored', async ({
    request,
  }) => {
    const plain = await quote(request, service.baseUrl, query(SOL, USDC, '1500000000'))
    expect(plain.status).toBe(200)
    for (const extra of ['&swapMode=ExactOut', '&mode=ExactOut&outAmount=1', '&unknownParameter=x']) {
      const withExtra = await quote(request, service.baseUrl, `${query(SOL, USDC, '1500000000')}${extra}`)
      expect(withExtra.status, extra).toBe(200)
      const { dataAgeMs: _ignored, ...body } = withExtra.json
      const { dataAgeMs: _ignoredPlain, ...plainBody } = plain.json
      expect(body, extra).toStrictEqual(plainBody)
      // The quote stays exact input: the amount in and the amount out are the input amount.
      expect(withExtra.json.inAmount, extra).toBe('1500000000')
      expect(withExtra.json.outAmount, extra).toBe('1500000000')
    }
  })

  test('Q-043-14 8.1 query rule: a bad or missing amount gives AMOUNT_NOT_VALID, never REQUEST_NOT_VALID or 500', async ({
    request,
  }) => {
    const cases = [
      query(SOL, USDC, null), // missing amount
      `${query(SOL, USDC, null)}&amount=`,
      query(SOL, null, 'abc'),
      `${query(SOL, USDC, '1')}&amount=2`, // amount given twice
      '', // no parameter at all
    ]
    for (const q of cases) {
      const r = await quote(request, service.baseUrl, q)
      expect(r.status, q).toBe(400)
      expect(r.json, q).toStrictEqual(AMOUNT_NOT_VALID)
    }
  })

  test('Q-043-15 8.1/12: bad requests give exact 8.1 bodies, no stack trace, and no unexpected error log line', async ({
    request,
  }) => {
    const before = service.output().length
    const answers = [
      await quote(request, service.baseUrl, query(SOL, USDC, 'abc')),
      await quote(request, service.baseUrl, query(UNKNOWN, USDC, '1000')),
      await quote(request, service.baseUrl, query(OLD_A, OLD_B, '1000')),
      await quote(request, service.baseUrl, query(DIS_A, DIS_C, '1000')),
      await quote(request, service.baseUrl, `${query(SOL, USDC, '1')}&amount=2`),
    ]
    for (const answer of answers) {
      expect(answer.status, 'never an unexpected error (500)').not.toBe(500)
      expect(answer.text).not.toMatch(/Exception|java\.|kotlin\.|dexagg\.|springframework|\bat [\w.$]+\(/)
    }
    await new Promise((done) => setTimeout(done, 300))
    const added = service.output().slice(before)
    expect(added).not.toContain('Unexpected error')
    expect(added).not.toContain('is in the quoted route')
  })

  // R1-1 of the Review (ADR-020): one answer comes from one snapshot. In both services the quote reads the
  // store first and asks the Clock for the time second; QA's clock publishes a different snapshot at that
  // moment, so a different snapshot is current after the quote read the store.

  test('Q-043-16 R1-1 case 1: a later snapshot without the route tokens still gives the whole 200 answer', async ({
    request,
  }) => {
    const first = await quote(request, gap.baseUrl, query(ONE, TWO, '1000000'))
    expect(first.status).toBe(200)
    expect(first.json.inputToken).toStrictEqual(ONE_A)
    expect(first.json.outputToken).toStrictEqual(TWO_A)
    expect(first.json.route).toStrictEqual([
      { dex: 'QA DEX', pool: 'qa-pool-a', input: ONE_A, output: TWO_A, inAmount: '1000000', outAmount: '1000000' },
    ])
    expect(first.text).not.toContain('INTERNAL_ERROR')
    // The next request sees the later, empty snapshot: the store really changed after the first store read.
    const second = await quote(request, gap.baseUrl, query(ONE, TWO, '1000000'))
    expect(second.status).toBe(404)
    expect(second.json).toStrictEqual(TOKEN_NOT_FOUND)
  })

  test('Q-043-17 R1-1 case 2: the answer shows the token records of the snapshot the route came from', async ({
    request,
  }) => {
    // The first request reads snapshot A and the clock publishes B; the second reads B and the clock
    // publishes A; and so on. So the answers must alternate A, B, A, B, ...
    const expected = [
      { pool: 'qa-pool-a', input: ONE_A, output: TWO_A },
      { pool: 'qa-pool-b', input: ONE_B, output: TWO_B },
    ]
    for (let i = 0; i < 6; i++) {
      const r = await quote(request, toggle.baseUrl, query(ONE, TWO, '1000000'))
      const snapshot = expected[i % 2]
      expect(r.status, `request ${i + 1}`).toBe(200)
      expect(r.json.inputToken, `request ${i + 1}`).toStrictEqual(snapshot.input)
      expect(r.json.outputToken, `request ${i + 1}`).toStrictEqual(snapshot.output)
      expect(
        r.json.route,
        `request ${i + 1}`,
      ).toStrictEqual([
        {
          dex: 'QA DEX',
          pool: snapshot.pool,
          input: snapshot.input,
          output: snapshot.output,
          inAmount: '1000000',
          outAmount: '1000000',
        },
      ])
    }
  })
})
