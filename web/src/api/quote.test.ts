import { afterEach, describe, expect, it, vi } from 'vitest'
import { getQuote, QUOTE_PATH, type QuoteAnswer } from './quote'

// Tests of the quote call (architecture.md 8.3, technical-standards.md 12).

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

describe('getQuote (architecture.md 8.3)', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('calls GET /api/v1/quote with the two mints and the amount, and gives a 200 8.3 body as a quote', async () => {
    const body = quoteBody()
    const fetchMock = vi.fn(async () => answer(200, JSON.stringify(body)))
    vi.stubGlobal('fetch', fetchMock)

    expect(await getQuote(SOL.mint, USDC.mint, '1500000000')).toEqual({ kind: 'quote', quote: body })
    expect(fetchMock).toHaveBeenCalledWith(
      `${QUOTE_PATH}?inputMint=${SOL.mint}&outputMint=${USDC.mint}&amount=1500000000`,
      expect.anything(),
    )
  })

  it('gives the message of an 8.1 error body', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () =>
        answer(422, '{"error":{"code":"NO_ROUTE_FOUND","message":"No route found between these tokens."}}'),
      ),
    )

    expect(await getQuote(SOL.mint, USDC.mint, '1')).toEqual({
      kind: 'error',
      message: 'No route found between these tokens.',
    })
  })

  it('gives failed on a network failure', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => {
        throw new TypeError('Failed to fetch')
      }),
    )

    expect(await getQuote(SOL.mint, USDC.mint, '1')).toEqual({ kind: 'failed' })
  })

  it.each([
    ['a 502 HTML page', 502, '<html>Bad Gateway</html>'],
    ['a 200 HTML page', 200, '<!doctype html><html></html>'],
    ['a 200 JSON body with no quote fields', 200, '{"result":"x"}'],
    ['a 200 body with a route that is not a list', 200, JSON.stringify({ ...quoteBody(), route: 'x' })],
    [
      'a 200 body with a hop of the wrong form',
      200,
      JSON.stringify({ ...quoteBody(), route: [{ dex: 'Raydium CLMM' }] }),
    ],
    [
      'a 200 body with an amount that is not a string of digits',
      200,
      JSON.stringify({ ...quoteBody(), outAmount: 212345678 }),
    ],
    [
      'a 200 body with a fractional data age',
      200,
      JSON.stringify({ ...quoteBody(), dataAgeMs: 2.5 }),
    ],
  ])('gives failed for %s', async (_, status, body) => {
    vi.stubGlobal('fetch', vi.fn(async () => answer(status, body)))

    expect(await getQuote(SOL.mint, USDC.mint, '1')).toEqual({ kind: 'failed' })
  })
})
