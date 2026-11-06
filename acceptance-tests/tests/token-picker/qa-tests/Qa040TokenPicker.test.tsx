// QA acceptance tests for SOLANADEXA-40 (technical-standards.md 10, "a part that cannot be
// reached from the outside yet"). This file is not part of the repository's web/; a Playwright
// spec copies it into a clean clone of the commit under test and runs it there. It uses the
// public contract of the picker (architecture.md 8.2 and 9.2) and a faked fetch, so web/src/api/
// runs too.
import { act, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Token } from '../api/tokens'
import { TokenPicker } from '../components/TokenPicker'

const USDC: Token = {
  mint: 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v',
  symbol: 'USDC',
  decimals: 6,
}
const BONK: Token = {
  mint: 'DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263',
  symbol: 'BONK',
  decimals: 5,
}
const SOL: Token = {
  mint: 'So11111111111111111111111111111111111111112',
  symbol: 'SOL',
  decimals: 9,
}
const NO_SYMBOL: Token = {
  mint: 'MintWithoutSymbol111111111111111111111111111111',
  symbol: '',
  decimals: 6,
}

type Answer = { status?: number; body: unknown }

function ok(tokens: Token[]): Answer {
  return { status: 200, body: { tokens } }
}

function notFound(message: string): Answer {
  return { status: 404, body: { error: { code: 'TOKEN_NOT_FOUND', message } } }
}

function toResponse(answer: Answer): Response {
  const status = answer.status ?? 200
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => answer.body,
  } as unknown as Response
}

let prepared: Answer[] = []
let calls: Array<{ url: string; headers: unknown }> = []
let pending: Array<{ url: string; resolve: (answer: Answer) => void }> = []

function prepare(answer: Answer): void {
  prepared.push(answer)
}

async function pendingCount(count: number): Promise<void> {
  await vi.waitFor(() => expect(pending).toHaveLength(count))
}

beforeEach(() => {
  prepared = []
  calls = []
  pending = []
  vi.stubGlobal(
    'fetch',
    vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input)
      calls.push({ url, headers: init?.headers })
      const answer = prepared.shift()
      if (answer !== undefined) return Promise.resolve(toResponse(answer))
      return new Promise<Response>((resolve) => {
        pending.push({ url, resolve: (next) => resolve(toResponse(next)) })
      })
    }),
  )
})

afterEach(() => {
  vi.unstubAllGlobals()
})

function renderPicker(onPick: (token: Token) => void = () => {}) {
  return render(<TokenPicker label="Token in" onPick={onPick} />)
}

async function search(text: string): Promise<void> {
  const user = userEvent.setup()
  const input = screen.getByLabelText('Token in')
  await user.clear(input)
  if (text !== '') await user.type(input, text)
  await user.click(screen.getByRole('button', { name: 'Search' }))
}

it('Q-040-1 F-14 AC 1, F-12 AC 5: a symbol search lists every token of the answer with its full mint, in API order', async () => {
  prepare(ok([USDC, BONK, SOL]))
  renderPicker()
  await search('US')

  const list = await screen.findByRole('list')
  const items = within(list).getAllByRole('listitem')
  expect(items).toHaveLength(3)
  expect(items[0]).toHaveTextContent(`USDC ${USDC.mint}`)
  expect(items[1]).toHaveTextContent(`BONK ${BONK.mint}`)
  expect(items[2]).toHaveTextContent(`SOL ${SOL.mint}`)
})

it('Q-040-2 F-14 AC 1: Enter in the input searches, without the Search button', async () => {
  prepare(ok([SOL]))
  renderPicker()
  const user = userEvent.setup()
  await user.type(screen.getByLabelText('Token in'), 'SOL')
  await user.keyboard('{Enter}')

  const list = await screen.findByRole('list')
  expect(within(list).getAllByRole('listitem')).toHaveLength(1)
  expect(within(list).getByRole('button')).toHaveTextContent(`SOL ${SOL.mint}`)
})

it('Q-040-3 F-14 AC 1: an address search gives exactly the one token of the answer', async () => {
  prepare(ok([USDC]))
  renderPicker()
  await search(USDC.mint)

  const list = await screen.findByRole('list')
  const items = within(list).getAllByRole('listitem')
  expect(items).toHaveLength(1)
  expect(items[0]).toHaveTextContent(`USDC ${USDC.mint}`)
})

it('Q-040-4 F-12 AC 5: a second search replaces the list with exactly the new answer, in its order', async () => {
  prepare(ok([USDC, BONK]))
  renderPicker()
  await search('US')
  let items = within(await screen.findByRole('list')).getAllByRole('listitem')
  expect(items).toHaveLength(2)

  prepare(ok([SOL]))
  await search('SOL')
  await screen.findByText(`SOL ${SOL.mint}`)
  items = within(screen.getByRole('list')).getAllByRole('listitem')
  expect(items).toHaveLength(1)
  expect(items[0]).toHaveTextContent(`SOL ${SOL.mint}`)
})

it('Q-040-5 F-12 AC 7: a token with no symbol is shown by its mint only', async () => {
  prepare(ok([NO_SYMBOL]))
  renderPicker()
  await search(NO_SYMBOL.mint)

  const list = await screen.findByRole('list')
  const item = within(list).getByRole('button')
  expect(item.textContent?.trim()).toBe(NO_SYMBOL.mint)
})

it('Q-040-6 F-12 AC 7: picking a token with no symbol shows its mint', async () => {
  prepare(ok([NO_SYMBOL]))
  renderPicker()
  await search(NO_SYMBOL.mint)
  const user = userEvent.setup()
  await user.click(await screen.findByRole('button', { name: NO_SYMBOL.mint }))

  const picked = screen.getByTestId('picked-token')
  expect(picked.textContent?.trim()).toBe(`Picked: ${NO_SYMBOL.mint}`)
})

it('Q-040-7 technical: an empty result shows "No matching tokens."', async () => {
  prepare(ok([]))
  renderPicker()
  await search('XYZ')

  expect(await screen.findByText('No matching tokens.')).toBeInTheDocument()
  expect(screen.queryByRole('list')).not.toBeInTheDocument()
})

it('Q-040-8 technical: TOKEN_NOT_FOUND shows the API message', async () => {
  prepare(notFound('Token not found. Check the symbol or the address.'))
  renderPicker()
  await search('notatoken')

  expect(await screen.findByText('Token not found. Check the symbol or the address.')).toBeInTheDocument()
  expect(screen.queryByRole('list')).not.toBeInTheDocument()
  expect(screen.queryByText('No matching tokens.')).not.toBeInTheDocument()
})

it('Q-040-9 technical: clicking a result picks the token, shows symbol and mint, and gives mint, symbol, decimals to the parent', async () => {
  const onPick = vi.fn()
  prepare(ok([USDC, BONK]))
  renderPicker(onPick)
  await search('US')

  const user = userEvent.setup()
  await user.click(await screen.findByRole('button', { name: `BONK ${BONK.mint}` }))

  expect(onPick).toHaveBeenCalledTimes(1)
  expect(onPick).toHaveBeenCalledWith(BONK)
  const picked = screen.getByTestId('picked-token')
  expect(picked).toHaveTextContent(`Picked: BONK ${BONK.mint}`)
  expect(screen.queryByRole('list')).not.toBeInTheDocument()
})

it('Q-040-10 architecture 8.2: the search calls GET /api/v1/tokens?query= with the text, URL-encoded', async () => {
  prepare(ok([]))
  renderPicker()
  await search('US DC&')

  await vi.waitFor(() => expect(calls).toHaveLength(1))
  expect(calls[0].url).toBe('/api/v1/tokens?query=US+DC%26')
  expect(calls[0].headers).toEqual({ Accept: 'application/json' })
})

it('Q-040-11 F-12 AC 5: an answer of an older search does not replace the list of the latest search', async () => {
  renderPicker()
  await search('USD')
  await pendingCount(1)
  await search('SOL')
  await pendingCount(2)

  await act(async () => pending[1].resolve(ok([SOL])))
  await screen.findByText(`SOL ${SOL.mint}`)

  await act(async () => pending[0].resolve(ok([USDC])))
  const items = within(screen.getByRole('list')).getAllByRole('listitem')
  expect(items).toHaveLength(1)
  expect(items[0]).toHaveTextContent(`SOL ${SOL.mint}`)
  expect(screen.queryByText(`USDC ${USDC.mint}`)).not.toBeInTheDocument()
})

it('Q-040-12 F-12 AC 5: an answer that arrives after a pick does not open the list again', async () => {
  prepare(ok([USDC]))
  renderPicker()
  await search('US')
  await screen.findByText(`USDC ${USDC.mint}`)

  await search('SOL')
  await pendingCount(1)
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: `USDC ${USDC.mint}` }))

  await act(async () => pending[0].resolve(ok([SOL])))
  expect(screen.queryByRole('list')).not.toBeInTheDocument()
  expect(screen.getByTestId('picked-token')).toHaveTextContent(`Picked: USDC ${USDC.mint}`)
})
