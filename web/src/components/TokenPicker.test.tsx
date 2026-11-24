import { act, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { TokenPicker } from './TokenPicker'

// Tests of the token picker (architecture.md 9.2) with the API faked.

const MINT_A = 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v'
const MINT_B = 'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB'
const MINT_C = 'So11111111111111111111111111111111111111112'

function fakeApi(status: number, body: unknown) {
  const fetchMock = vi.fn(
    async () =>
      new Response(JSON.stringify(body), {
        status,
        headers: { 'Content-Type': 'application/json' },
      }),
  )
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

/** A fake API that answers with the given status and raw body text. */
function fakeRawApi(status: number, body: string) {
  const fetchMock = vi.fn(
    async () =>
      new Response(body, {
        status,
        headers: { 'Content-Type': 'application/json' },
      }),
  )
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

/** A response that the test resolves or rejects later. */
function deferredResponse() {
  let resolve!: (response: Response) => void
  let reject!: (error: unknown) => void
  const promise = new Promise<Response>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

/** Checks that the search box has its given name as visible text, tied to the box (PD-43). */
function expectVisibleName(name: string) {
  const label = screen.getByText(name, { selector: 'label' })
  const box = screen.getByRole('textbox', { name })
  expect(box).toHaveAttribute('id', label.getAttribute('for'))
}

function tokensAnswer(tokens: Array<{ mint: string; symbol: string; decimals: number }>) {
  return new Response(JSON.stringify({ tokens }), {
    status: 200,
    headers: { 'Content-Type': 'application/json' },
  })
}

describe('TokenPicker (architecture.md 9.2)', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('SOLANADEXA-14 AC 11: the given name is visible text before a search, with results, after a pick, and after a failed search', async () => {
    vi.stubGlobal(
      'fetch',
      vi
        .fn()
        .mockResolvedValueOnce(tokensAnswer([{ mint: MINT_A, symbol: 'USDC', decimals: 6 }]))
        .mockRejectedValueOnce(new TypeError('Failed to fetch')),
    )
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)

    expectVisibleName('Input token')

    await userEvent.type(screen.getByLabelText('Input token'), 'USDC{Enter}')
    await screen.findByRole('listitem')
    expectVisibleName('Input token')

    await userEvent.click(screen.getByRole('button', { name: `USDC ${MINT_A}` }))
    expectVisibleName('Input token')

    await userEvent.type(screen.getByLabelText('Input token'), 'X{Enter}')
    expect(await screen.findByText('Tokens could not be loaded.')).toBeInTheDocument()
    expectVisibleName('Input token')
  })

  it('SOLANADEXA-14 AC 11: an error answer keeps the given name visible', async () => {
    fakeApi(404, { error: { code: 'TOKEN_NOT_FOUND', message: 'Token not found.' } })
    render(<TokenPicker label="Output token" onPick={vi.fn()} />)

    await userEvent.type(screen.getByLabelText('Output token'), `${MINT_A}{Enter}`)

    expect(await screen.findByText('Token not found.')).toBeInTheDocument()
    expectVisibleName('Output token')
  })

  it('SOLANADEXA-12 AC 5: several matches are listed in API order, each with symbol and full mint', async () => {
    const fetchMock = fakeApi(200, {
      tokens: [
        { mint: MINT_B, symbol: 'USDC', decimals: 6 },
        { mint: MINT_A, symbol: 'USDC', decimals: 6 },
      ],
    })
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)

    await userEvent.type(screen.getByLabelText('Input token'), 'USDC')
    await userEvent.click(screen.getByRole('button', { name: 'Search' }))

    const items = await screen.findAllByRole('listitem')
    expect(items.map((i) => i.textContent)).toEqual([`USDC ${MINT_B}`, `USDC ${MINT_A}`])
    expect(fetchMock).toHaveBeenCalledWith('/api/v1/tokens?query=USDC', expect.anything())
  })

  it('SOLANADEXA-14 AC 1: Enter searches, and an address gives one token', async () => {
    fakeApi(200, { tokens: [{ mint: MINT_A, symbol: 'USDC', decimals: 6 }] })
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)

    await userEvent.type(screen.getByLabelText('Input token'), `${MINT_A}{Enter}`)

    expect(await screen.findAllByRole('listitem')).toHaveLength(1)
  })

  it('SOLANADEXA-12 AC 7: a token with no symbol is shown by its mint only', async () => {
    fakeApi(200, { tokens: [{ mint: MINT_C, symbol: '', decimals: 9 }] })
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)

    await userEvent.type(screen.getByLabelText('Input token'), `${MINT_C}{Enter}`)

    const item = await screen.findByRole('listitem')
    expect(item.textContent).toBe(MINT_C)
  })

  it('an empty result shows "No matching tokens."', async () => {
    fakeApi(200, { tokens: [] })
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)

    await userEvent.type(screen.getByLabelText('Input token'), 'NOPE{Enter}')

    expect(await screen.findByText('No matching tokens.')).toBeInTheDocument()
    expect(screen.queryByRole('listitem')).not.toBeInTheDocument()
  })

  it('TOKEN_NOT_FOUND shows the API message', async () => {
    fakeApi(404, { error: { code: 'TOKEN_NOT_FOUND', message: 'Token not found.' } })
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)

    await userEvent.type(screen.getByLabelText('Input token'), `${MINT_A}{Enter}`)

    expect(await screen.findByText('Token not found.')).toBeInTheDocument()
    expect(screen.queryByText('No matching tokens.')).not.toBeInTheDocument()
  })

  it('clicking a result gives the token to the parent and shows symbol and mint', async () => {
    fakeApi(200, { tokens: [{ mint: MINT_A, symbol: 'USDC', decimals: 6 }] })
    const onPick = vi.fn()
    render(<TokenPicker label="Input token" onPick={onPick} />)
    await userEvent.type(screen.getByLabelText('Input token'), 'USDC{Enter}')

    await userEvent.click(await screen.findByRole('button', { name: `USDC ${MINT_A}` }))

    expect(onPick).toHaveBeenCalledWith({ mint: MINT_A, symbol: 'USDC', decimals: 6 })
    expect(within(screen.getByTestId('picked-token')).getByText(`Picked: USDC ${MINT_A}`)).toBeInTheDocument()
  })

  it('a picked token with no symbol shows its mint', async () => {
    fakeApi(200, { tokens: [{ mint: MINT_C, symbol: '', decimals: 9 }] })
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)
    await userEvent.type(screen.getByLabelText('Input token'), `${MINT_C}{Enter}`)

    await userEvent.click(await screen.findByRole('button', { name: MINT_C }))

    expect(screen.getByTestId('picked-token').textContent).toBe(`Picked: ${MINT_C}`)
  })

  it('R1-1: an answer of an older search does not replace the answer of the latest search', async () => {
    const waiting: Array<(r: Response) => void> = []
    vi.stubGlobal(
      'fetch',
      vi.fn(() => new Promise<Response>((resolve) => waiting.push(resolve))),
    )
    const answer = (symbol: string, mint: string) =>
      new Response(JSON.stringify({ tokens: [{ mint, symbol, decimals: 6 }] }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      })
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)
    const input = screen.getByLabelText('Input token')

    await userEvent.type(input, 'USD{Enter}')
    await userEvent.clear(input)
    await userEvent.type(input, 'SOL{Enter}')
    expect(waiting).toHaveLength(2)

    await act(async () => waiting[1](answer('SOL', MINT_C)))
    expect(await screen.findByText(`SOL ${MINT_C}`)).toBeInTheDocument()
    await act(async () => waiting[0](answer('USDC', MINT_A)))

    expect(screen.getAllByRole('listitem').map((i) => i.textContent)).toEqual([`SOL ${MINT_C}`])
  })

  it('R1-1: a late answer does not open the list again after a pick', async () => {
    const waiting: Array<(r: Response) => void> = []
    vi.stubGlobal(
      'fetch',
      vi.fn(() => new Promise<Response>((resolve) => waiting.push(resolve))),
    )
    const answer = (symbol: string, mint: string) =>
      new Response(JSON.stringify({ tokens: [{ mint, symbol, decimals: 6 }] }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      })
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)
    const input = screen.getByLabelText('Input token')

    await userEvent.type(input, 'SOL{Enter}')
    await act(async () => waiting[0](answer('SOL', MINT_C)))
    await userEvent.type(input, 'X{Enter}')
    await userEvent.click(await screen.findByRole('button', { name: `SOL ${MINT_C}` }))
    await act(async () => waiting[1](answer('SOLX', MINT_A)))

    expect(screen.queryByRole('listitem')).not.toBeInTheDocument()
    expect(screen.getByTestId('picked-token').textContent).toBe(`Picked: SOL ${MINT_C}`)
  })

  it('SOLANADEXA-12 AC 10: a network failure shows the fixed text only', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => {
        throw new TypeError('Failed to fetch')
      }),
    )
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)

    await userEvent.type(screen.getByLabelText('Input token'), 'USDC{Enter}')

    expect(await screen.findByText('Tokens could not be loaded.')).toBeInTheDocument()
    expect(screen.queryByRole('listitem')).not.toBeInTheDocument()
    expect(screen.queryByText('No matching tokens.')).not.toBeInTheDocument()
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
  ])(
    'SOLANADEXA-12 AC 10: %s shows the fixed text only',
    async (_, status, body) => {
      fakeRawApi(status, body)
      render(<TokenPicker label="Input token" onPick={vi.fn()} />)

      await userEvent.type(screen.getByLabelText('Input token'), 'USDC{Enter}')

      expect(await screen.findByText('Tokens could not be loaded.')).toBeInTheDocument()
      expect(screen.queryByRole('listitem')).not.toBeInTheDocument()
      expect(screen.queryByText('No matching tokens.')).not.toBeInTheDocument()
    },
  )

  it('SOLANADEXA-12 AC 10: a picked token stays shown after a failed search', async () => {
    vi.stubGlobal(
      'fetch',
      vi
        .fn()
        .mockResolvedValueOnce(tokensAnswer([{ mint: MINT_A, symbol: 'USDC', decimals: 6 }]))
        .mockRejectedValueOnce(new TypeError('Failed to fetch')),
    )
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)
    const input = screen.getByLabelText('Input token')

    await userEvent.type(input, 'USDC{Enter}')
    await userEvent.click(await screen.findByRole('button', { name: `USDC ${MINT_A}` }))
    await userEvent.type(input, 'X{Enter}')

    expect(await screen.findByText('Tokens could not be loaded.')).toBeInTheDocument()
    expect(screen.getByTestId('picked-token').textContent).toBe(`Picked: USDC ${MINT_A}`)
    expect(screen.queryByRole('listitem')).not.toBeInTheDocument()
    expect(screen.queryByText('No matching tokens.')).not.toBeInTheDocument()
  })

  it.each([
    [
      'a result list',
      new Response(JSON.stringify({ tokens: [{ mint: MINT_A, symbol: 'USDC', decimals: 6 }] }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
      'listitem',
    ],
    [
      'an empty result',
      new Response('{"tokens":[]}', {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
      'No matching tokens.',
    ],
    [
      'TOKEN_NOT_FOUND',
      new Response('{"error":{"code":"TOKEN_NOT_FOUND","message":"Token not found."}}', {
        status: 404,
        headers: { 'Content-Type': 'application/json' },
      }),
      'Token not found.',
    ],
  ])('SOLANADEXA-12 AC 10: %s replaces the fixed text', async (_, response, expected) => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockRejectedValueOnce(new TypeError('Failed to fetch')).mockResolvedValueOnce(response),
    )
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)
    const input = screen.getByLabelText('Input token')

    await userEvent.type(input, 'USDC{Enter}')
    expect(await screen.findByText('Tokens could not be loaded.')).toBeInTheDocument()

    await userEvent.type(input, 'X{Enter}')
    if (expected === 'listitem') {
      expect(await screen.findByRole('listitem')).toBeInTheDocument()
    } else {
      expect(await screen.findByText(expected)).toBeInTheDocument()
    }
    expect(screen.queryByText('Tokens could not be loaded.')).not.toBeInTheDocument()
  })

  it('a failure of an older search changes nothing', async () => {
    const older = deferredResponse()
    const newer = deferredResponse()
    const responses = [older.promise, newer.promise]
    let call = 0
    vi.stubGlobal(
      'fetch',
      vi.fn(() => responses[call++]),
    )
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)
    const input = screen.getByLabelText('Input token')

    await userEvent.type(input, 'USD{Enter}')
    await userEvent.clear(input)
    await userEvent.type(input, 'SOL{Enter}')

    await act(async () => newer.resolve(tokensAnswer([{ mint: MINT_C, symbol: 'SOL', decimals: 9 }])))
    expect(await screen.findByText(`SOL ${MINT_C}`)).toBeInTheDocument()

    await act(async () => older.reject(new TypeError('Failed to fetch')))

    expect(screen.getByText(`SOL ${MINT_C}`)).toBeInTheDocument()
    expect(screen.queryByText('Tokens could not be loaded.')).not.toBeInTheDocument()
  })

  it('a failure that arrives after a pick changes nothing', async () => {
    const first = deferredResponse()
    const late = deferredResponse()
    const responses = [first.promise, late.promise]
    let call = 0
    vi.stubGlobal(
      'fetch',
      vi.fn(() => responses[call++]),
    )
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)
    const input = screen.getByLabelText('Input token')

    await userEvent.type(input, 'SOL{Enter}')
    await act(async () => first.resolve(tokensAnswer([{ mint: MINT_C, symbol: 'SOL', decimals: 9 }])))
    await userEvent.type(input, 'X{Enter}')
    await userEvent.click(await screen.findByRole('button', { name: `SOL ${MINT_C}` }))

    await act(async () => late.reject(new TypeError('Failed to fetch')))

    expect(screen.queryByText('Tokens could not be loaded.')).not.toBeInTheDocument()
    expect(screen.getByTestId('picked-token').textContent).toBe(`Picked: SOL ${MINT_C}`)
  })

  it('a 500 INTERNAL_ERROR body shows "Internal error."', async () => {
    fakeRawApi(500, '{"error":{"code":"INTERNAL_ERROR","message":"Internal error."}}')
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)

    await userEvent.type(screen.getByLabelText('Input token'), 'USDC{Enter}')

    expect(await screen.findByText('Internal error.')).toBeInTheDocument()
    expect(screen.queryByText('Tokens could not be loaded.')).not.toBeInTheDocument()
  })

  it('SOLANADEXA-12 AC 11: an empty text is searched and shows "No matching tokens."', async () => {
    const fetchMock = fakeApi(200, { tokens: [] })
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)

    await userEvent.type(screen.getByLabelText('Input token'), '{Enter}')

    expect(await screen.findByText('No matching tokens.')).toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledWith('/api/v1/tokens?query=', expect.anything())
  })

  it('SOLANADEXA-12 AC 11: a text of only spaces is searched and shows "No matching tokens."', async () => {
    const fetchMock = fakeApi(200, { tokens: [] })
    render(<TokenPicker label="Input token" onPick={vi.fn()} />)

    await userEvent.type(screen.getByLabelText('Input token'), '   {Enter}')

    expect(await screen.findByText('No matching tokens.')).toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledWith('/api/v1/tokens?query=+++', expect.anything())
  })
})
