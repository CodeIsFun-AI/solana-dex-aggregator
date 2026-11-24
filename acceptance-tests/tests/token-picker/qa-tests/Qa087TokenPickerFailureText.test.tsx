// QA acceptance tests for SOLANADEXA-87 (technical-standards.md 10, "a part that cannot be
// reached from the outside yet"). This file is not part of the repository's web/; a Playwright
// spec copies it into a clean clone of the commit under test and runs it there. It uses only
// the public contract of the picker (architecture.md 8.2 and 9.2) and a faked fetch, so that
// web/src/api/ runs too.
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

const FIXED_TEXT = 'Tokens could not be loaded.'
const NO_MATCH = 'No matching tokens.'

/**
 * One faked answer of the token search:
 * a JSON body with a status, an HTML page, an empty body, or a network failure.
 */
type Answer =
  | { kind: 'json'; status: number; body: unknown }
  | { kind: 'html'; status: number }
  | { kind: 'empty'; status: number }
  | { kind: 'network' }

function ok(tokens: Token[]): Answer {
  return { kind: 'json', status: 200, body: { tokens } }
}

function apiError(status: number, code: string, message: string): Answer {
  return { kind: 'json', status, body: { error: { code, message } } }
}

let prepared: Answer[] = []
let calls: Array<{ url: string }> = []
let pending: Array<{
  url: string
  resolve: (answer: Answer) => void
  reject: (error: unknown) => void
}> = []

function prepare(answer: Answer): void {
  prepared.push(answer)
}

async function pendingCount(count: number): Promise<void> {
  await vi.waitFor(() => expect(pending).toHaveLength(count))
}

function toResponse(answer: Answer): Response {
  if (answer.kind === 'network') throw new TypeError('Failed to fetch')
  return {
    ok: answer.status >= 200 && answer.status < 300,
    status: answer.status,
    json: async () => {
      if (answer.kind === 'json') return answer.body
      throw new SyntaxError('Unexpected token < in JSON')
    },
  } as unknown as Response
}

beforeEach(() => {
  prepared = []
  calls = []
  pending = []
  vi.stubGlobal(
    'fetch',
    vi.fn((input: RequestInfo | URL) => {
      const url = String(input)
      calls.push({ url })
      const answer = prepared.shift()
      if (answer !== undefined) {
        try {
          return Promise.resolve(toResponse(answer))
        } catch (error) {
          return Promise.reject(error)
        }
      }
      return new Promise<Response>((resolve, reject) => {
        pending.push({
          url,
          resolve: (next) => {
            try {
              resolve(toResponse(next))
            } catch (error) {
              reject(error)
            }
          },
          reject,
        })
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

/** The fixed text is shown, and nothing else that a search can show. */
async function expectFixedTextOnly(): Promise<void> {
  expect(await screen.findByText(FIXED_TEXT)).toBeInTheDocument()
  expect(screen.queryByRole('list')).not.toBeInTheDocument()
  expect(screen.queryByText(NO_MATCH)).not.toBeInTheDocument()
}

// --- SOLANADEXA-12 AC 10: every form of "no 8.1 answer" ---

it('Q-087-1 F-12 AC 10: a network failure shows only "Tokens could not be loaded."', async () => {
  prepare({ kind: 'network' })
  renderPicker()
  await search('USDC')
  await expectFixedTextOnly()
})

it('Q-087-2 F-12 AC 10: a 502 HTML page shows only "Tokens could not be loaded."', async () => {
  prepare({ kind: 'html', status: 502 })
  renderPicker()
  await search('USDC')
  await expectFixedTextOnly()
})

it('Q-087-3 F-12 AC 10: a 5xx answer with an empty body shows only "Tokens could not be loaded."', async () => {
  prepare({ kind: 'empty', status: 503 })
  renderPicker()
  await search('USDC')
  await expectFixedTextOnly()
})

it('Q-087-4 F-12 AC 10: an error status with JSON that is not 8.1 shows only "Tokens could not be loaded."', async () => {
  prepare({ kind: 'json', status: 500, body: { unexpected: true } })
  renderPicker()
  await search('USDC')
  await expectFixedTextOnly()
})

it('Q-087-5 F-12 AC 10: a 200 HTML page shows only "Tokens could not be loaded."', async () => {
  prepare({ kind: 'html', status: 200 })
  renderPicker()
  await search('USDC')
  await expectFixedTextOnly()
})

it('Q-087-6 F-12 AC 10: a 200 JSON body with no "tokens" list shows only "Tokens could not be loaded."', async () => {
  prepare({ kind: 'json', status: 200, body: { count: 0 } })
  renderPicker()
  await search('USDC')
  await expectFixedTextOnly()
})

it('Q-087-7 F-12 AC 10: a 200 body with a token of the wrong form shows only "Tokens could not be loaded."', async () => {
  prepare({
    kind: 'json',
    status: 200,
    body: { tokens: [{ mint: 42, symbol: 'USDC', decimals: 6 }] },
  })
  renderPicker()
  await search('USDC')
  await expectFixedTextOnly()
})

it('Q-087-8 F-12 AC 10 / 9.2: a 200 body in the 8.1 error form is no 8.2 body, so it shows only the fixed text', async () => {
  prepare({
    kind: 'json',
    status: 200,
    body: { error: { code: 'INTERNAL_ERROR', message: 'Internal error.' } },
  })
  renderPicker()
  await search('USDC')
  await expectFixedTextOnly()
  expect(screen.queryByText('Internal error.')).not.toBeInTheDocument()
})

it('Q-087-9 F-12 AC 10: a failed search removes a result list that was shown, and shows only the fixed text', async () => {
  prepare(ok([USDC, BONK]))
  renderPicker()
  await search('US')
  expect(within(await screen.findByRole('list')).getAllByRole('listitem')).toHaveLength(2)

  prepare({ kind: 'network' })
  await search('SOL')
  await expectFixedTextOnly()
})

it('Q-087-10 F-12 AC 10: a token picked earlier stays picked and shown after a failed search', async () => {
  prepare(ok([USDC]))
  renderPicker()
  await search('US')
  const user = userEvent.setup()
  await user.click(await screen.findByRole('button', { name: `USDC ${USDC.mint}` }))
  expect(screen.getByTestId('picked-token')).toHaveTextContent(`Picked: USDC ${USDC.mint}`)

  prepare({ kind: 'network' })
  await search('SOL')
  await expectFixedTextOnly()
  expect(screen.getByTestId('picked-token')).toHaveTextContent(`Picked: USDC ${USDC.mint}`)
})

// --- SOLANADEXA-12 AC 10: the next readable answer replaces the text ---

it('Q-087-11 F-12 AC 10: a later result list replaces the fixed text', async () => {
  prepare({ kind: 'network' })
  renderPicker()
  await search('US')
  await expectFixedTextOnly()

  prepare(ok([SOL]))
  await search('SOL')
  const items = within(await screen.findByRole('list')).getAllByRole('listitem')
  expect(items).toHaveLength(1)
  expect(items[0]).toHaveTextContent(`SOL ${SOL.mint}`)
  expect(screen.queryByText(FIXED_TEXT)).not.toBeInTheDocument()
})

it('Q-087-12 F-12 AC 10: a later empty result replaces the fixed text with "No matching tokens."', async () => {
  prepare({ kind: 'network' })
  renderPicker()
  await search('US')
  await expectFixedTextOnly()

  prepare(ok([]))
  await search('XYZ')
  expect(await screen.findByText(NO_MATCH)).toBeInTheDocument()
  expect(screen.queryByText(FIXED_TEXT)).not.toBeInTheDocument()
})

it('Q-087-13 F-12 AC 10: a later TOKEN_NOT_FOUND answer replaces the fixed text with its message', async () => {
  prepare({ kind: 'network' })
  renderPicker()
  await search('US')
  await expectFixedTextOnly()

  prepare(apiError(404, 'TOKEN_NOT_FOUND', 'Token not found.'))
  await search('notatoken')
  expect(await screen.findByText('Token not found.')).toBeInTheDocument()
  expect(screen.queryByText(FIXED_TEXT)).not.toBeInTheDocument()
  expect(screen.queryByRole('list')).not.toBeInTheDocument()
  expect(screen.queryByText(NO_MATCH)).not.toBeInTheDocument()
})

// --- Technical: only the latest call changes what the picker shows ---

it('Q-087-14 technical: a failure of an older search shows no text and changes nothing', async () => {
  renderPicker()
  await search('USD')
  await pendingCount(1)
  await search('SOL')
  await pendingCount(2)

  await act(async () => pending[1].resolve(ok([SOL])))
  await screen.findByText(`SOL ${SOL.mint}`)

  await act(async () => pending[0].reject(new TypeError('Failed to fetch')))
  const items = within(screen.getByRole('list')).getAllByRole('listitem')
  expect(items).toHaveLength(1)
  expect(items[0]).toHaveTextContent(`SOL ${SOL.mint}`)
  expect(screen.queryByText(FIXED_TEXT)).not.toBeInTheDocument()
  expect(screen.queryByText(NO_MATCH)).not.toBeInTheDocument()
})

it('Q-087-15 technical: a failure that arrives after a pick shows no text and changes nothing', async () => {
  prepare(ok([USDC]))
  renderPicker()
  await search('US')
  await screen.findByText(`USDC ${USDC.mint}`)

  // A search is still running when the user picks the token of the earlier list.
  await search('SOL')
  await pendingCount(1)
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: `USDC ${USDC.mint}` }))

  await act(async () => pending[0].reject(new TypeError('Failed to fetch')))

  expect(screen.queryByText(FIXED_TEXT)).not.toBeInTheDocument()
  expect(screen.queryByRole('list')).not.toBeInTheDocument()
  expect(screen.queryByText(NO_MATCH)).not.toBeInTheDocument()
  expect(screen.getByTestId('picked-token')).toHaveTextContent(`Picked: USDC ${USDC.mint}`)
})

// --- Technical: an 8.1 error body with a 5xx status shows its own message ---

it('Q-087-16 technical: a 500 INTERNAL_ERROR body shows "Internal error.", not the fixed text', async () => {
  prepare(apiError(500, 'INTERNAL_ERROR', 'Internal error.'))
  renderPicker()
  await search('USDC')

  expect(await screen.findByText('Internal error.')).toBeInTheDocument()
  expect(screen.queryByText(FIXED_TEXT)).not.toBeInTheDocument()
  expect(screen.queryByRole('list')).not.toBeInTheDocument()
  expect(screen.queryByText(NO_MATCH)).not.toBeInTheDocument()
})

// --- SOLANADEXA-12 AC 11: an empty text and a text of only spaces ---

it('Q-087-17 F-12 AC 11: an empty text is searched, and the empty answer shows "No matching tokens."', async () => {
  prepare(ok([]))
  renderPicker()
  await search('')

  expect(await screen.findByText(NO_MATCH)).toBeInTheDocument()
  expect(calls).toHaveLength(1)
  expect(calls[0].url).toBe('/api/v1/tokens?query=')
  expect(screen.queryByText(FIXED_TEXT)).not.toBeInTheDocument()
})

it('Q-087-18 F-12 AC 11: a text of only spaces is searched, and the empty answer shows "No matching tokens."', async () => {
  prepare(ok([]))
  renderPicker()
  await search('   ')

  expect(await screen.findByText(NO_MATCH)).toBeInTheDocument()
  expect(calls).toHaveLength(1)
  expect(calls[0].url).toBe('/api/v1/tokens?query=+++')
  expect(screen.queryByText(FIXED_TEXT)).not.toBeInTheDocument()
})

// --- SOLANADEXA-12 AC 10: the fixed text is the only message left ---

it('Q-087-19 F-12 AC 10: a failed search after a TOKEN_NOT_FOUND answer clears its message and shows only the fixed text', async () => {
  prepare(apiError(404, 'TOKEN_NOT_FOUND', 'Token not found.'))
  renderPicker()
  await search('notatoken')
  expect(await screen.findByText('Token not found.')).toBeInTheDocument()

  prepare({ kind: 'network' })
  await search('USDC')
  await expectFixedTextOnly()
  expect(screen.queryByText('Token not found.')).not.toBeInTheDocument()
})
