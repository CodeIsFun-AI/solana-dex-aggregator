import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  COMPARE_PATH,
  getComparison,
  type ComparisonAnswer,
  type ComparisonJupiter,
} from './compare'
import type { QuoteAnswer } from './quote'

// Tests of the comparison call (architecture.md 8.5.3, technical-standards.md 12).

const USDC = { mint: 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v', symbol: 'USDC', decimals: 6 }
const SOL = { mint: 'So11111111111111111111111111111111111111112', symbol: 'SOL', decimals: 9 }

function answer(status: number, body: string): Response {
  return new Response(body, { status, headers: { 'Content-Type': 'application/json' } })
}

function quoteBody(): QuoteAnswer {
  return {
    inputToken: SOL,
    outputToken: USDC,
    inAmount: '1500000000',
    outAmount: '212345678',
    dataAgeMs: 2300,
    route: [
      {
        dex: 'Raydium CLMM',
        pool: 'POOL1',
        input: SOL,
        output: USDC,
        inAmount: '1500000000',
        outAmount: '212345678',
      },
    ],
  }
}

function jupiterBody(overrides: Partial<ComparisonJupiter> = {}): ComparisonJupiter {
  return {
    name: 'Jupiter Metis',
    available: true,
    message: null,
    inAmount: '1500000000',
    outAmount: '212300000',
    route: [
      {
        dex: 'Whirlpool',
        pool: 'JPOOL',
        input: SOL,
        output: USDC,
        inAmount: '1500000000',
        outAmount: '212300000',
        bps: 10000,
      },
    ],
    limits: { fr1DexesOnly: 'APPLIED', noSplitRoutes: 'APPLIED' },
    ...overrides,
  }
}

function comparisonBody(): ComparisonAnswer {
  return {
    ours: { quote: quoteBody(), error: null },
    jupiter: jupiterBody(),
    difference: '+0.02 %',
  }
}

describe('getComparison (architecture.md 8.5.3)', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('calls GET /api/v1/compare with the two mints and the amount, and gives a 200 8.5.3 body', async () => {
    const body = comparisonBody()
    const fetchMock = vi.fn(async () => answer(200, JSON.stringify(body)))
    vi.stubGlobal('fetch', fetchMock)

    expect(await getComparison(SOL.mint, USDC.mint, '1500000000')).toEqual({
      kind: 'comparison',
      answer: body,
    })
    expect(fetchMock).toHaveBeenCalledWith(
      `${COMPARE_PATH}?inputMint=${SOL.mint}&outputMint=${USDC.mint}&amount=1500000000`,
      expect.anything(),
    )
  })

  it('gives a not-available Jupiter answer as a comparison', async () => {
    const body: ComparisonAnswer = {
      ...comparisonBody(),
      jupiter: jupiterBody({
        available: false,
        message: 'Jupiter quote not available.',
        inAmount: null,
        outAmount: null,
        route: null,
        limits: null,
      }),
      difference: null,
    }
    vi.stubGlobal('fetch', vi.fn(async () => answer(200, JSON.stringify(body))))

    expect(await getComparison(SOL.mint, USDC.mint, '1')).toEqual({ kind: 'comparison', answer: body })
  })

  it('gives the message of an 8.1 error body', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () =>
        answer(400, '{"error":{"code":"SAME_TOKEN","message":"Input and output token are the same."}}'),
      ),
    )

    expect(await getComparison(SOL.mint, USDC.mint, '1')).toEqual({
      kind: 'error',
      message: 'Input and output token are the same.',
    })
  })

  it('gives failed on a network failure', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => {
        throw new TypeError('Failed to fetch')
      }),
    )

    expect(await getComparison(SOL.mint, USDC.mint, '1')).toEqual({ kind: 'failed' })
  })

  const wrongForms: Array<[string, number, string]> = [
    ['a 502 HTML page', 502, '<html>Bad Gateway</html>'],
    ['a 200 HTML page', 200, '<!doctype html><html></html>'],
    ['a 200 JSON body with no comparison fields', 200, '{"result":"x"}'],
    [
      'a body with both ours.quote and ours.error set',
      200,
      JSON.stringify({
        ...comparisonBody(),
        ours: { quote: quoteBody(), error: { code: 'NO_ROUTE_FOUND', message: 'x' } },
      }),
    ],
    [
      'a body with neither ours.quote nor ours.error',
      200,
      JSON.stringify({ ...comparisonBody(), ours: { quote: null, error: null } }),
    ],
    [
      'a body with a malformed ours.quote',
      200,
      JSON.stringify({
        ...comparisonBody(),
        ours: { quote: { ...quoteBody(), route: 'x' }, error: null },
      }),
    ],
    [
      'an available Jupiter answer with no route',
      200,
      JSON.stringify({ ...comparisonBody(), jupiter: jupiterBody({ route: null }) }),
    ],
    [
      'an available Jupiter answer with an unknown limit value',
      200,
      JSON.stringify({
        ...comparisonBody(),
        jupiter: {
          name: 'Jupiter Metis',
          available: true,
          message: null,
          inAmount: '1500000000',
          outAmount: '212300000',
          route: [
            {
              dex: 'Whirlpool',
              pool: 'JPOOL',
              input: SOL,
              output: USDC,
              inAmount: '1500000000',
              outAmount: '212300000',
              bps: 10000,
            },
          ],
          limits: { fr1DexesOnly: 'MAYBE', noSplitRoutes: 'APPLIED' },
        },
      }),
    ],
    [
      'a not-available Jupiter answer with an amount',
      200,
      JSON.stringify({
        ...comparisonBody(),
        jupiter: jupiterBody({
          available: false,
          message: 'Jupiter quote not available.',
          route: null,
          limits: null,
        }),
      }),
    ],
    [
      'a Jupiter route token with text decimals',
      200,
      JSON.stringify({
        ...comparisonBody(),
        jupiter: {
          name: 'Jupiter Metis',
          available: true,
          message: null,
          inAmount: '1500000000',
          outAmount: '212300000',
          route: [
            {
              dex: 'Whirlpool',
              pool: 'JPOOL',
              input: SOL,
              output: { ...USDC, decimals: '6' },
              inAmount: '1500000000',
              outAmount: '212300000',
              bps: 10000,
            },
          ],
          limits: { fr1DexesOnly: 'APPLIED', noSplitRoutes: 'APPLIED' },
        },
      }),
    ],
    [
      'a difference that is a number',
      200,
      JSON.stringify({ ...comparisonBody(), difference: 0.02 }),
    ],
  ]

  it.each(wrongForms)('gives failed for %s', async (_, status, body) => {
    vi.stubGlobal('fetch', vi.fn(async () => answer(status, body)))

    expect(await getComparison(SOL.mint, USDC.mint, '1')).toEqual({ kind: 'failed' })
  })
})
