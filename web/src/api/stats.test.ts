import { afterEach, describe, expect, it, vi } from 'vitest'
import { getProviderStats } from './stats'

function answer(status: number, body: string): Response {
  return new Response(body, { status, headers: { 'Content-Type': 'application/json' } })
}

const STATS_BODY = {
  startedAt: '2026-10-27T10:00:00Z',
  providers: [
    {
      name: 'free-1',
      kind: 'FREE',
      requests: 120,
      errors: 2,
      responseTimeMs: { p80: 90, p90: 120, p95: 150, p99: 300 },
      dataDelaySeconds: 0.4,
    },
    {
      name: 'paid-1',
      kind: 'PAID',
      requests: 0,
      errors: 0,
      responseTimeMs: { p80: 0, p90: 0, p95: 0, p99: 0 },
      dataDelaySeconds: null,
    },
  ],
}

describe('getProviderStats (architecture.md 8.4)', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('calls GET /api/v1/rpc-providers/stats and gives a 200 stats body as stats', async () => {
    const fetchMock = vi.fn(async () => answer(200, JSON.stringify(STATS_BODY)))
    vi.stubGlobal('fetch', fetchMock)

    expect(await getProviderStats()).toEqual({ kind: 'stats', stats: STATS_BODY })
    expect(fetchMock).toHaveBeenCalledWith('/api/v1/rpc-providers/stats', expect.anything())
  })

  it('gives the message of an 8.1 error body', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => answer(500, '{"error":{"code":"INTERNAL_ERROR","message":"Internal error."}}')),
    )

    expect(await getProviderStats()).toEqual({ kind: 'error', message: 'Internal error.' })
  })

  it('gives failed on a network failure', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => {
        throw new TypeError('Failed to fetch')
      }),
    )

    expect(await getProviderStats()).toEqual({ kind: 'failed' })
  })

  it.each([
    ['a 502 HTML page', 502, '<html>Bad Gateway</html>'],
    ['an error status with JSON that is not 8.1', 500, '{"message":"x"}'],
    ['a 200 HTML page', 200, '<!doctype html><html></html>'],
    ['a 200 JSON body that is not a stats body', 200, '{"tokens":[]}'],
    [
      'a 200 body with a provider that has a wrong kind',
      200,
      JSON.stringify({ ...STATS_BODY, providers: [{ ...STATS_BODY.providers[0], kind: 'OTHER' }] }),
    ],
    [
      'a 200 body with a provider that has no response times',
      200,
      JSON.stringify({
        ...STATS_BODY,
        providers: [{ ...STATS_BODY.providers[0], responseTimeMs: undefined }],
      }),
    ],
  ])('gives failed for %s', async (_, status, body) => {
    vi.stubGlobal('fetch', vi.fn(async () => answer(status, body)))

    expect(await getProviderStats()).toEqual({ kind: 'failed' })
  })
})
