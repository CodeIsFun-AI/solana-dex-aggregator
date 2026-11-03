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

describe('TokenPicker (architecture.md 9.2)', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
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
})
