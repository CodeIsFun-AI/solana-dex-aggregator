import { expect, test } from '@playwright/test'
import { join } from 'node:path'
import { ServiceWithQaController } from '../api-errors/service-with-qa-controller'

// SOLANADEXA-39 — GET /api/v1/tokens (architecture.md 8.2, 8.1; SOLANADEXA-12 AC 1-7).
// The service jar of a clean clone is started from outside. QA's test-only class
// (qa-publisher/dexagg/app/qa039) is added to the class path and publishes a test snapshot into the
// MarketStore bean at start. All checks go over real HTTP.

const PUBLISHER = join(__dirname, 'qa-publisher', 'dexagg', 'app', 'qa039', 'Qa039Publisher.java')

const USDC_A = 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v'
const USDC_B = '7kbnvuGBxxj8AG9qp8Scn56muWGaRaFqxg1FsRp3PaFT'
const USDC_C = 'Bn9vWqd2X1aJjaoHt8ZZnyZqhxkS3gCfWRcCZmQmPzSS'
const NO_SYMBOL = '9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin'
const WIF = 'EKpQGSJtjMFqKZ9KQanSqYXRcF8fBopzLHYxdM65zcjm'
const LONG_SYMBOL = 'A'.repeat(64)
const LONG_ADDRESS = 'DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263'
const GHOST = 'HhJpBhRRn4g56VmyYt9xT5Rg6hT5f7xYDvgcPzkPz2Mx'
const UNKNOWN = '4k3Dyjzvzp8eMZWUXbBCjEvwSkkk59S5iCNLY3QrkX6R'

// Sorted by mint (string order): 7kbn..., Bn9v..., EPjF...
const USDC_TOKENS = [
  { mint: USDC_B, symbol: 'USDC', decimals: 6 },
  { mint: USDC_C, symbol: 'usdc', decimals: 8 },
  { mint: USDC_A, symbol: 'USDC', decimals: 6 },
]
const NOT_FOUND = { error: { code: 'TOKEN_NOT_FOUND', message: 'Token not found.' } }
const EMPTY = { tokens: [] }

let service: ServiceWithQaController
let emptyService: ServiceWithQaController

test.beforeAll(async () => {
  service = new ServiceWithQaController(PUBLISHER)
  await service.start()
  process.env.QA039_EMPTY = '1'
  try {
    emptyService = new ServiceWithQaController(PUBLISHER)
    await emptyService.start()
  } finally {
    delete process.env.QA039_EMPTY
  }
})

test.afterAll(() => {
  service?.stop()
  emptyService?.stop()
})

async function search(request: any, base: string, rawQuery: string) {
  const response = await request.get(`${base}/api/v1/tokens${rawQuery}`)
  const text = await response.text()
  return { status: response.status() as number, type: response.headers()['content-type'] as string, text, json: JSON.parse(text) }
}

const q = (value: string) => `?query=${encodeURIComponent(value)}`

test.describe('SOLANADEXA-39 token search API from the outside', () => {
  test('Q-039-1 AC 1: a symbol shared by several tokens gives all of them, sorted by mint, exact JSON', async ({ request }) => {
    const r = await search(request, service.baseUrl, q('USDC'))
    expect(r.status).toBe(200)
    expect(r.type).toMatch(/^application\/json/)
    expect(r.json).toStrictEqual({ tokens: USDC_TOKENS })
  })

  test('Q-039-2 AC 6: a symbol search ignores upper and lower case', async ({ request }) => {
    for (const text of ['usdc', 'UsDc', 'Usdc']) {
      const r = await search(request, service.baseUrl, q(text))
      expect(r.status, text).toBe(200)
      expect(r.json, text).toStrictEqual({ tokens: USDC_TOKENS })
    }
    expect((await search(request, service.baseUrl, q('wif'))).json).toStrictEqual({ tokens: [{ mint: WIF, symbol: 'WIF', decimals: 6 }] })
  })

  test('Q-039-3 AC 6: a symbol that only starts with, ends with, or contains the text finds nothing', async ({ request }) => {
    for (const text of ['USD', 'US', 'SDC', 'USDCX', 'U', 'SOLX']) {
      const r = await search(request, service.baseUrl, q(text))
      expect(r.status, text).toBe(200)
      expect(r.json, text).toStrictEqual(EMPTY)
    }
  })

  test('Q-039-4 AC 1: no symbol match gives 200 and an empty list', async ({ request }) => {
    const r = await search(request, service.baseUrl, q('NOSUCHSYMBOL'))
    expect(r.status).toBe(200)
    expect(r.json).toStrictEqual(EMPTY)
  })

  test('Q-039-5 AC 3: the address of a token with a pool gives exactly that token', async ({ request }) => {
    for (const [mint, token] of [
      [USDC_A, USDC_TOKENS[2]],
      [USDC_B, USDC_TOKENS[0]],
      [WIF, { mint: WIF, symbol: 'WIF', decimals: 6 }],
    ] as const) {
      const r = await search(request, service.baseUrl, q(mint))
      expect(r.status, mint).toBe(200)
      expect(r.json, mint).toStrictEqual({ tokens: [token] })
    }
  })

  test('Q-039-6 AC 4: an unknown address gives 404 TOKEN_NOT_FOUND in the 8.1 form', async ({ request }) => {
    const r = await search(request, service.baseUrl, q(UNKNOWN))
    expect(r.status).toBe(404)
    expect(r.type).toMatch(/^application\/json/)
    expect(r.json).toStrictEqual(NOT_FOUND)
  })

  test('Q-039-7 5.5 step 2: an address in another case is never an address result (no token is returned)', async ({ request }) => {
    // The lower-case text is no valid address, so 5.5 gives a symbol result (empty) or "not found"; both hold no token.
    const r = await search(request, service.baseUrl, q(USDC_A.toLowerCase()))
    expect([200, 404]).toContain(r.status)
    expect(r.text).not.toContain(USDC_A)
    if (r.status === 200) expect(r.json).toStrictEqual(EMPTY)
    else expect(r.json).toStrictEqual(NOT_FOUND)
  })

  test('Q-039-8 AC 2: a token with no pool is not found by address (404) and not by symbol (empty)', async ({ request }) => {
    const byAddress = await search(request, service.baseUrl, q(GHOST))
    expect(byAddress.status).toBe(404)
    expect(byAddress.json).toStrictEqual(NOT_FOUND)
    const bySymbol = await search(request, service.baseUrl, q('GHOST'))
    expect(bySymbol.status).toBe(200)
    expect(bySymbol.json).toStrictEqual(EMPTY)
  })

  test('Q-039-9 AC 7: a token with no symbol is found by address, shown with an empty symbol', async ({ request }) => {
    const r = await search(request, service.baseUrl, q(NO_SYMBOL))
    expect(r.status).toBe(200)
    expect(r.json).toStrictEqual({ tokens: [{ mint: NO_SYMBOL, symbol: '', decimals: 5 }] })
  })

  test('Q-039-10 AC 7: a token with no symbol is never found by a symbol search', async ({ request }) => {
    for (const raw of ['?query=', '?query=%20', '?query=%20%20%20', q('null')]) {
      const r = await search(request, service.baseUrl, raw)
      expect(r.status, raw).toBe(200)
      expect(r.json, raw).toStrictEqual(EMPTY)
    }
  })

  test('Q-039-11 8.2: a missing query gives 200 {"tokens": []}, not REQUEST_NOT_VALID', async ({ request }) => {
    for (const raw of ['', '?', '?other=1', '?Query=USDC']) {
      const r = await search(request, service.baseUrl, raw)
      expect(r.status, raw).toBe(200)
      expect(r.json, raw).toStrictEqual(EMPTY)
    }
  })

  test('Q-039-12 8.1: query given twice is one text (joined with a comma): never 400 or 500', async ({ request }) => {
    for (const raw of [
      `?query=USDC&query=USDC`,
      `?query=USDC&query=WIF`,
      `?query=${USDC_A}&query=${USDC_A}`,
      `?query=&query=`,
      `?query=USDC&query=`,
    ]) {
      const r = await search(request, service.baseUrl, raw)
      expect(r.status, raw).toBe(200)
      expect(Array.isArray(r.json.tokens), raw).toBe(true)
      // "USDC,USDC" is no symbol and no address of a token: nothing is found.
      expect(r.json, raw).toStrictEqual(EMPTY)
    }
  })

  test('Q-039-13 5.5: the query is trimmed', async ({ request }) => {
    const sym = await search(request, service.baseUrl, '?query=%20%20USDC%20')
    expect(sym.status).toBe(200)
    expect(sym.json).toStrictEqual({ tokens: USDC_TOKENS })
    const addr = await search(request, service.baseUrl, `?query=%20${WIF}%20`)
    expect(addr.status).toBe(200)
    expect(addr.json).toStrictEqual({ tokens: [{ mint: WIF, symbol: 'WIF', decimals: 6 }] })
  })

  test('Q-039-14 5.5 edge: a 64-character symbol is found, 65 characters give an empty result', async ({ request }) => {
    const ok = await search(request, service.baseUrl, q(LONG_SYMBOL))
    expect(ok.status).toBe(200)
    expect(ok.json).toStrictEqual({ tokens: [{ mint: LONG_ADDRESS, symbol: LONG_SYMBOL, decimals: 0 }] })
    for (const text of [LONG_SYMBOL + 'A', 'A'.repeat(1000), 'A'.repeat(7000)]) {
      const r = await search(request, service.baseUrl, q(text))
      expect(r.status, `${text.length}`).toBe(200)
      expect(r.json, `${text.length}`).toStrictEqual(EMPTY)
    }
  })

  test('Q-039-15 FX-5, 8.2 exact form: only mint, symbol, decimals; decimals is a number; no price', async ({ request }) => {
    const r = await search(request, service.baseUrl, q('USDC'))
    expect(r.text).not.toMatch(/price/i)
    for (const token of r.json.tokens) {
      expect(Object.keys(token)).toEqual(['mint', 'symbol', 'decimals'])
      expect(typeof token.mint).toBe('string')
      expect(typeof token.symbol).toBe('string')
      expect(typeof token.decimals).toBe('number')
    }
    expect(Object.keys(r.json)).toEqual(['tokens'])
    const a = await search(request, service.baseUrl, q(WIF))
    expect(a.text).not.toMatch(/price/i)
    expect(Object.keys(a.json.tokens[0])).toEqual(['mint', 'symbol', 'decimals'])
  })

  test('Q-039-16 AC 5: the same search gives the same answer every time (one search, one snapshot)', async ({ request }) => {
    const first = await search(request, service.baseUrl, q('usdc'))
    for (let i = 0; i < 5; i++) {
      expect((await search(request, service.baseUrl, q('usdc'))).text).toBe(first.text)
    }
  })

  test('Q-039-17 AC 2, 4 and first start: an empty store gives an empty list by symbol and TOKEN_NOT_FOUND by address', async ({ request }) => {
    const sym = await search(request, emptyService.baseUrl, q('USDC'))
    expect(sym.status).toBe(200)
    expect(sym.json).toStrictEqual(EMPTY)
    const addr = await search(request, emptyService.baseUrl, q(USDC_A))
    expect(addr.status).toBe(404)
    expect(addr.json).toStrictEqual(NOT_FOUND)
    const none = await search(request, emptyService.baseUrl, '')
    expect(none.status).toBe(200)
    expect(none.json).toStrictEqual(EMPTY)
  })

  test('Q-039-18 8.1: no inner details in any answer and no ERROR line in the log for these requests', async ({ request }) => {
    const answers = [
      await search(request, service.baseUrl, q(UNKNOWN)),
      await search(request, service.baseUrl, '?query=USDC&query=WIF'),
      await search(request, service.baseUrl, q('A'.repeat(5000))),
    ]
    for (const r of answers) {
      expect(r.text).not.toMatch(/Exception|java\.|kotlin\.|dexagg\.|springframework|\bat [\w.$]+\(/)
      expect(r.status).toBeLessThan(500)
    }
    await new Promise((done) => setTimeout(done, 500))
    expect(service.output()).not.toContain('Unexpected error')
    expect(service.output().split('\n').filter((l) => /\bERROR\b/.test(l))).toEqual([])
  })

  test('Q-039-19 8.1 query rule, 12 Security: a query that is not valid UTF-8 gives 400 REQUEST_NOT_VALID and no ERROR log line', async ({ request }) => {
    // architecture 8.1: parameters the server cannot read give 400 REQUEST_NOT_VALID, logged at DEBUG.
    for (const raw of ['?query=%FF%FE', '?query=%C3', '?query=%E2%82']) {
      const r = await request.get(`${service.baseUrl}/api/v1/tokens${raw}`)
      expect(r.status(), raw).toBe(400)
      expect(await r.json(), raw).toEqual({ error: { code: 'REQUEST_NOT_VALID', message: 'Request not valid.' } })
    }
    await new Promise((done) => setTimeout(done, 500))
    expect(service.output().split('\n').filter((l) => /\bERROR\b/.test(l))).toEqual([])
  })
})
