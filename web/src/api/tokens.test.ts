import { afterEach, describe, expect, it, vi } from 'vitest'
import { searchTokens } from './tokens'

// Tests of the token search call (architecture.md 8.2, technical-standards.md 12).

const MINT_A = 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v'

function answer(status: number, body: string): Response {
  return new Response(body, { status, headers: { 'Content-Type': 'application/json' } })
}

describe('searchTokens (architecture.md 8.2)', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('calls GET /api/v1/tokens with the text and gives a 200 8.2 body as tokens', async () => {
    const body = { tokens: [{ mint: MINT_A, symbol: 'USDC', decimals: 6 }] }
    const fetchMock = vi.fn(async () => answer(200, JSON.stringify(body)))
    vi.stubGlobal('fetch', fetchMock)

    expect(await searchTokens('USDC')).toEqual({ kind: 'tokens', tokens: body.tokens })
    expect(fetchMock).toHaveBeenCalledWith('/api/v1/tokens?query=USDC', expect.anything())
  })

  it('gives an empty 8.2 body as an empty token list, not as a failure', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => answer(200, '{"tokens":[]}')))

    expect(await searchTokens('NOPE')).toEqual({ kind: 'tokens', tokens: [] })
  })

  it('gives the message of an 8.1 error body', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => answer(404, '{"error":{"code":"TOKEN_NOT_FOUND","message":"Token not found."}}')),
    )

    expect(await searchTokens(MINT_A)).toEqual({ kind: 'error', message: 'Token not found.' })
  })

  it('gives the message of an 8.1 error body with a 5xx status', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => answer(500, '{"error":{"code":"INTERNAL_ERROR","message":"Internal error."}}')),
    )

    expect(await searchTokens('USDC')).toEqual({ kind: 'error', message: 'Internal error.' })
  })

  it('gives failed on a network failure', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => {
        throw new TypeError('Failed to fetch')
      }),
    )

    expect(await searchTokens('USDC')).toEqual({ kind: 'failed' })
  })

  it.each([
    ['a 502 HTML page', 502, '<html>Bad Gateway</html>'],
    ['a 5xx with an empty body', 500, ''],
    ['an error status with JSON that is not 8.1', 500, '{"message":"x"}'],
    ['a 200 HTML page', 200, '<!doctype html><html></html>'],
    ['a 200 JSON body with no tokens', 200, '{"result":[]}'],
    [
      'a 200 body with a token of the wrong form',
      200,
      JSON.stringify({ tokens: [{ mint: MINT_A, symbol: 'USDC' }] }),
    ],
  ])('gives failed for %s', async (_, status, body) => {
    vi.stubGlobal('fetch', vi.fn(async () => answer(status, body)))

    expect(await searchTokens('USDC')).toEqual({ kind: 'failed' })
  })
})
