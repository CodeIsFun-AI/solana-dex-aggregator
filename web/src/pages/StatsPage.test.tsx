import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { StatsPage } from './StatsPage'

// Tests of the statistics page (architecture.md 9.4, PD-29) with the API faked.

interface FakeProvider {
  name: string
  kind: 'FREE' | 'PAID'
  requests: number
  errors: number
  responseTimeMs: { p80: number; p90: number; p95: number; p99: number }
  dataDelaySeconds: number | null
}

function provider(name: string, extra: Partial<FakeProvider> = {}): FakeProvider {
  return {
    name,
    kind: 'FREE',
    requests: 120,
    errors: 2,
    responseTimeMs: { p80: 90, p90: 120, p95: 150, p99: 300 },
    dataDelaySeconds: 0.4,
    ...extra,
  }
}

function statsBody(providers: FakeProvider[], startedAt = '2026-10-27T10:00:00Z'): string {
  return JSON.stringify({ startedAt, providers })
}

function json(status: number, body: string): Response {
  return new Response(body, { status, headers: { 'Content-Type': 'application/json' } })
}

const ERROR_BODY = '{"error":{"code":"INTERNAL_ERROR","message":"Internal error."}}'

/** A fake API whose answers are given one by one, so a test can look at the page while a call runs. */
function fakeApi() {
  const pending: ((response: Response | Error) => void)[] = []
  const fetchMock = vi.fn(
    () =>
      new Promise<Response>((resolve, reject) => {
        pending.push((r) => (r instanceof Error ? reject(r) : resolve(r)))
      }),
  )
  vi.stubGlobal('fetch', fetchMock)
  return {
    fetchMock,
    /** Answers the oldest open call. */
    answer(response: Response | Error) {
      const next = pending.shift()
      if (next === undefined) throw new Error('No call is open')
      next(response)
    },
  }
}

/** A fake API that gives the same answer to every call. */
function fixedApi(status: number, body: string) {
  const fetchMock = vi.fn(async () => json(status, body))
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

function refreshButton() {
  return screen.getByRole('button', { name: 'Refresh' })
}

function rowTexts(): string[][] {
  return within(screen.getByRole('table'))
    .getAllByRole('row')
    .slice(1)
    .map((row) => within(row).getAllByRole('cell').map((cell) => cell.textContent ?? ''))
}

describe('StatsPage (architecture.md 9.4)', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('SOLANADEXA-16 AC 10: shows the column headers of 9.4 in this order', async () => {
    fixedApi(200, statsBody([provider('free-1')]))
    render(<StatsPage />)

    const headers = await screen.findAllByRole('columnheader')
    expect(headers.map((h) => h.textContent)).toEqual([
      'Name',
      'Kind',
      'Requests',
      'Errors',
      'p80 (ms)',
      'p90 (ms)',
      'p95 (ms)',
      'p99 (ms)',
      'Data delay (seconds)',
    ])
  })

  it('SOLANADEXA-16 AC 10: shows "Counted since: " and startedAt exactly as the API gives it', async () => {
    fixedApi(200, statsBody([provider('free-1')], '2026-10-27T10:00:00.123+02:00'))
    render(<StatsPage />)

    const line = await screen.findByText(/^Counted since: /)
    expect(line.textContent).toBe('Counted since: 2026-10-27T10:00:00.123+02:00')
  })

  it('SOLANADEXA-16 AC 1, 5, 6: shows every provider in API order with every number as given, and no credit count', async () => {
    const fetchMock = fixedApi(
      200,
      statsBody([
        provider('paid-1', {
          kind: 'PAID',
          requests: 1234567,
          errors: 1000,
          responseTimeMs: { p80: 1500, p90: 2500, p95: 10000, p99: 123456 },
          dataDelaySeconds: 1.2,
        }),
        provider('free-1'),
      ]),
    )
    render(<StatsPage />)

    await screen.findByRole('table')
    expect(fetchMock).toHaveBeenCalledWith('/api/v1/rpc-providers/stats', expect.anything())
    expect(rowTexts()).toEqual([
      ['paid-1', 'PAID', '1234567', '1000', '1500', '2500', '10000', '123456', '1.2'],
      ['free-1', 'FREE', '120', '2', '90', '120', '150', '300', '0.4'],
    ])
    expect(screen.queryByText(/credit/i)).not.toBeInTheDocument()
  })

  it('SOLANADEXA-16 AC 5, 7: shows the data delay with exactly one decimal place, and null as "not known"', async () => {
    fixedApi(
      200,
      // Written as the API writes them: a JSON number 0.0 or 4.0 reads as 0 or 4 in JavaScript.
      '{"startedAt":"2026-10-27T10:00:00Z","providers":[' +
        ['0.0', '4.0', '1.2', '12.0', '0.4', 'null']
          .map(
            (delay, i) =>
              `{"name":"p${i}","kind":"FREE","requests":1,"errors":0,` +
              `"responseTimeMs":{"p80":1,"p90":1,"p95":1,"p99":1},"dataDelaySeconds":${delay}}`,
          )
          .join(',') +
        ']}',
    )
    render(<StatsPage />)

    await screen.findByRole('table')
    expect(rowTexts().map((cells) => cells[8])).toEqual([
      '0.0',
      '4.0',
      '1.2',
      '12.0',
      '0.4',
      'not known',
    ])
  })

  it('SOLANADEXA-16 AC 12: an 8.1 error shows only its message, with no table and no Counted since line', async () => {
    fixedApi(500, ERROR_BODY)
    render(<StatsPage />)

    expect(await screen.findByText('Internal error.')).toBeInTheDocument()
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
    expect(screen.queryByText(/Counted since/)).not.toBeInTheDocument()
    expect(screen.queryByText('Statistics could not be loaded.')).not.toBeInTheDocument()
  })

  it('SOLANADEXA-16 AC 12: a network failure shows only "Statistics could not be loaded."', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => {
        throw new TypeError('Failed to fetch')
      }),
    )
    render(<StatsPage />)

    expect(await screen.findByText('Statistics could not be loaded.')).toBeInTheDocument()
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
    expect(screen.queryByText(/Counted since/)).not.toBeInTheDocument()
  })

  it.each([
    ['a proxy 502 HTML page', 502, '<html><body>Bad Gateway</body></html>'],
    ['a 200 answer that is not JSON', 200, '<!doctype html><html></html>'],
    ['a 200 JSON answer that is not a stats body', 200, '{"something":"else"}'],
  ])(
    'SOLANADEXA-16 AC 12: %s shows only "Statistics could not be loaded."',
    async (_, status, body) => {
      vi.stubGlobal('fetch', vi.fn(async () => new Response(body, { status })))
      render(<StatsPage />)

      expect(await screen.findByText('Statistics could not be loaded.')).toBeInTheDocument()
      expect(screen.queryByRole('table')).not.toBeInTheDocument()
      expect(screen.queryByText(/Counted since/)).not.toBeInTheDocument()
    },
  )

  it('SOLANADEXA-16 AC 11: on the first load Refresh is disabled and nothing else is shown, with no loading text', () => {
    fakeApi()
    render(<StatsPage />)

    expect(refreshButton()).toBeDisabled()
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
    expect(screen.queryByText(/Counted since/)).not.toBeInTheDocument()
    expect(document.body).toHaveTextContent(/^Refresh$/)
  })

  it('SOLANADEXA-16 AC 11: Refresh calls the API again, is disabled while the call runs, keeps the earlier table, then shows the new numbers', async () => {
    const api = fakeApi()
    render(<StatsPage />)
    api.answer(json(200, statsBody([provider('free-1', { requests: 10 })])))
    await screen.findByRole('table')
    expect(refreshButton()).toBeEnabled()

    await userEvent.click(refreshButton())

    expect(api.fetchMock).toHaveBeenCalledTimes(2)
    expect(refreshButton()).toBeDisabled()
    expect(rowTexts()[0][2]).toBe('10')
    expect(screen.getByText('Counted since: 2026-10-27T10:00:00Z')).toBeInTheDocument()

    api.answer(
      json(200, statsBody([provider('free-1', { requests: 25 })], '2026-11-02T08:00:00Z')),
    )

    expect(await screen.findByText('Counted since: 2026-11-02T08:00:00Z')).toBeInTheDocument()
    expect(rowTexts()[0][2]).toBe('25')
    expect(refreshButton()).toBeEnabled()
  })

  it('SOLANADEXA-16 AC 11: while a Refresh runs after an error, the earlier error text stays', async () => {
    const api = fakeApi()
    render(<StatsPage />)
    api.answer(json(500, ERROR_BODY))
    await screen.findByText('Internal error.')

    await userEvent.click(refreshButton())

    expect(refreshButton()).toBeDisabled()
    expect(screen.getByText('Internal error.')).toBeInTheDocument()
  })

  it.each([
    ['an 8.1 error', () => json(500, ERROR_BODY), 'Internal error.'],
    ['a network failure', () => new TypeError('Failed to fetch'), 'Statistics could not be loaded.'],
  ])(
    'SOLANADEXA-16 AC 11, 12: a successful Refresh after %s shows the table and removes the error text',
    async (_, failure, errorText) => {
      const api = fakeApi()
      render(<StatsPage />)
      api.answer(failure())
      await screen.findByText(errorText)

      await userEvent.click(refreshButton())
      api.answer(json(200, statsBody([provider('free-1')])))

      expect(await screen.findByRole('table')).toBeInTheDocument()
      expect(screen.getByText('Counted since: 2026-10-27T10:00:00Z')).toBeInTheDocument()
      expect(screen.queryByText(errorText)).not.toBeInTheDocument()
    },
  )

  it('SOLANADEXA-16 AC 12: a failed Refresh after a table removes the table and shows the error', async () => {
    const api = fakeApi()
    render(<StatsPage />)
    api.answer(json(200, statsBody([provider('free-1')])))
    await screen.findByRole('table')

    await userEvent.click(refreshButton())
    api.answer(json(500, ERROR_BODY))

    expect(await screen.findByText('Internal error.')).toBeInTheDocument()
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
    expect(screen.queryByText(/Counted since/)).not.toBeInTheDocument()
  })
})
