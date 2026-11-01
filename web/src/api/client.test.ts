import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError, ApiResponseNotReadableError, apiGet } from './client'

function answer(status: number, body: string): Response {
  return new Response(body, { status, headers: { 'Content-Type': 'application/json' } })
}

describe('apiGet', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('turns an error body of architecture.md 8.1 into an ApiError with code and message', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () =>
        answer(404, '{"error":{"code":"TOKEN_NOT_FOUND","message":"Token not found."}}'),
      ),
    )

    const error = await apiGet('/api/v1/tokens', { query: 'x' }).catch((e: unknown) => e)

    expect(error).toBeInstanceOf(ApiError)
    expect(error).toMatchObject({ status: 404, code: 'TOKEN_NOT_FOUND', message: 'Token not found.' })
  })

  it('returns the JSON body of a success and sends the query parameters', async () => {
    const fetchMock = vi.fn(async () => answer(200, '{"tokens":[]}'))
    vi.stubGlobal('fetch', fetchMock)

    const body = await apiGet<{ tokens: unknown[] }>('/api/v1/tokens', {
      query: 'SOL USDC',
      missing: undefined,
    })

    expect(body).toEqual({ tokens: [] })
    expect(fetchMock).toHaveBeenCalledWith('/api/v1/tokens?query=SOL+USDC', expect.anything())
  })

  it('calls the path without a query when there are no parameters', async () => {
    const fetchMock = vi.fn(async () => answer(200, '{}'))
    vi.stubGlobal('fetch', fetchMock)

    await apiGet('/api/v1/rpc-providers/stats')

    expect(fetchMock).toHaveBeenCalledWith('/api/v1/rpc-providers/stats', expect.anything())
  })

  it.each([
    ['not JSON', '<html>Bad Gateway</html>'],
    ['JSON without an error object', '{"message":"x"}'],
    ['an error object without a message', '{"error":{"code":"INTERNAL_ERROR"}}'],
  ])('gives ApiResponseNotReadableError for a body that is %s', async (_, body) => {
    vi.stubGlobal('fetch', vi.fn(async () => answer(502, body)))

    const error = await apiGet('/api/v1/quote').catch((e: unknown) => e)

    expect(error).toBeInstanceOf(ApiResponseNotReadableError)
    expect(error).toMatchObject({ status: 502 })
  })
})
