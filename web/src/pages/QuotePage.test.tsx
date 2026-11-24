import { act, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { QUOTE_PATH, type QuoteAnswer } from '../api/quote'
import { TOKENS_PATH, type Token } from '../api/tokens'
import { QuotePage } from './QuotePage'

// Tests of the quote page (architecture.md 9.3, SOLANADEXA-44) with the API faked.

const USDC: Token = { mint: 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v', symbol: 'USDC', decimals: 6 }
const SOL: Token = { mint: 'So11111111111111111111111111111111111111112', symbol: 'SOL', decimals: 9 }
const NO_SYMBOL: Token = { mint: 'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB', symbol: '', decimals: 6 }
const ALL_TOKENS = [USDC, SOL, NO_SYMBOL]

function jsonAnswer(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
}

function quoteAnswer(overrides: Partial<QuoteAnswer> = {}): QuoteAnswer {
  return {
    inputToken: { ...SOL },
    outputToken: { ...USDC },
    inAmount: '1500000000',
    outAmount: '212345678',
    dataAgeMs: 2300,
    route: [
      {
        dex: 'Raydium CLMM',
        pool: 'POOL1',
        input: { ...SOL },
        output: { ...USDC },
        inAmount: '1500000000',
        outAmount: '212345678',
      },
    ],
    ...overrides,
  }
}

/** A stubbed `fetch`: the token search gives every token, the quote call goes to `quote`. */
function stubApi(quote: (url: string) => Promise<Response>) {
  const calls: string[] = []
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      calls.push(url)
      if (url.startsWith(TOKENS_PATH)) return jsonAnswer(200, { tokens: ALL_TOKENS })
      return quote(url)
    }),
  )
  return {
    quoteCalls: () => calls.filter((url) => url.startsWith(QUOTE_PATH)),
  }
}

/** A response that the test resolves later. */
function deferred() {
  let resolve!: (response: Response) => void
  const promise = new Promise<Response>((res) => {
    resolve = res
  })
  return { promise, resolve }
}

/** Searches with the picker that has this label and picks the result with this token's mint. */
async function pick(label: 'Input token' | 'Output token', token: Token) {
  const input = screen.getByLabelText(label)
  await userEvent.clear(input)
  await userEvent.type(input, token.symbol === '' ? token.mint : token.symbol)
  const picker = input.closest('div')
  if (picker === null) throw new Error('the picker is not inside a div')
  await userEvent.click(within(picker).getByRole('button', { name: 'Search' }))
  await userEvent.click(await within(picker).findByRole('button', { name: new RegExp(token.mint) }))
}

async function pickBoth() {
  await pick('Input token', SOL)
  await pick('Output token', USDC)
}

function quoteButton() {
  return screen.getByRole('button', { name: 'Get quote' })
}

/** The page with both tokens picked and the given amount typed. */
async function pageReady(amount: string) {
  render(<QuotePage />)
  await pickBoth()
  if (amount !== '') await userEvent.type(screen.getByLabelText('Amount'), amount)
}

/** The three boxes, in page order, with the visible name each one must show (PD-43). */
const BOX_NAMES = ['Input token', 'Output token', 'Amount'] as const

/** Checks that each box has its name as visible text, tied to the box, and as its accessible name. */
function expectVisibleBoxNames() {
  for (const name of BOX_NAMES) {
    const label = screen.getByText(name, { selector: 'label' })
    const box = screen.getByRole('textbox', { name })
    expect(box).toHaveAttribute('id', label.getAttribute('for'))
  }
}

describe('QuotePage (architecture.md 9.3)', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('SOLANADEXA-14 AC 11: the three boxes show their names before any pick and after both picks', async () => {
    stubApi(async () => jsonAnswer(200, quoteAnswer()))
    render(<QuotePage />)

    expectVisibleBoxNames()
    await pickBoth()
    expectVisibleBoxNames()
  })

  it('SOLANADEXA-14 AC 11: each token box keeps its own name after the other token is picked', async () => {
    stubApi(async () => jsonAnswer(200, quoteAnswer()))
    render(<QuotePage />)

    await pick('Input token', SOL)
    expectVisibleBoxNames()
    await pick('Output token', USDC)
    expectVisibleBoxNames()
  })

  it('SOLANADEXA-14 AC 5: has no wallet connection and no swap action', () => {
    stubApi(async () => jsonAnswer(200, quoteAnswer()))
    render(<QuotePage />)
    expect(screen.getAllByRole('button').map((button) => button.textContent)).toEqual([
      'Search',
      'Search',
      'Get quote',
    ])
    expect(screen.queryByText(/wallet/i)).not.toBeInTheDocument()
    expect(screen.queryByText(/swap/i)).not.toBeInTheDocument()
  })

  const missingTokenCases: Array<[string, () => Promise<void>]> = [
    ['no token is picked', async () => undefined],
    [
      'only the input token is picked',
      async () => {
        await pick('Input token', SOL)
      },
    ],
    [
      'only the output token is picked',
      async () => {
        await pick('Output token', USDC)
      },
    ],
  ]

  it.each(missingTokenCases)(
    'SOLANADEXA-14 AC 10: with %s, "Get quote" is disabled, Enter makes no call, and no message appears',
    async (_, setUp) => {
      const api = stubApi(async () => jsonAnswer(200, quoteAnswer()))
      render(<QuotePage />)
      await setUp()

      expect(quoteButton()).toBeDisabled()
      await userEvent.type(screen.getByLabelText('Amount'), '1.5{Enter}')

      expect(api.quoteCalls()).toHaveLength(0)
      expect(screen.queryByText('Amount not valid.')).not.toBeInTheDocument()
      expect(screen.queryByText('Quote could not be loaded.')).not.toBeInTheDocument()
    },
  )

  it('SOLANADEXA-14 AC 10: with both tokens picked the button is enabled, and an empty amount shows Amount not valid. with no call', async () => {
    const api = stubApi(async () => jsonAnswer(200, quoteAnswer()))
    render(<QuotePage />)
    await pickBoth()

    expect(quoteButton()).toBeEnabled()
    await userEvent.click(quoteButton())

    expect(await screen.findByText('Amount not valid.')).toBeInTheDocument()
    expect(api.quoteCalls()).toHaveLength(0)
  })

  it('SOLANADEXA-14 AC 2, 3 (technical): calls the API with the smallest-unit amount and shows the route, the amounts, and the data age', async () => {
    const api = stubApi(async () => jsonAnswer(200, quoteAnswer()))
    await pageReady('1.5')

    await userEvent.click(quoteButton())

    expect(await screen.findByText('Raydium CLMM: SOL → USDC')).toBeInTheDocument()
    expect(api.quoteCalls()).toEqual([
      `${QUOTE_PATH}?inputMint=${SOL.mint}&outputMint=${USDC.mint}&amount=1500000000`,
    ])
    expect(screen.getByText('Input amount: 1.5')).toBeInTheDocument()
    expect(screen.getByText('Output amount: 212.345678')).toBeInTheDocument()
    expect(screen.getByText('Data age: 2.3 s')).toBeInTheDocument()
  })

  it('SOLANADEXA-14 AC 1 (technical): shows a route token with no symbol by its mint', async () => {
    stubApi(async () =>
      jsonAnswer(
        200,
        quoteAnswer({
          outputToken: { ...NO_SYMBOL },
          route: [
            {
              dex: 'Orca Whirlpools',
              pool: 'POOL2',
              input: { ...SOL },
              output: { ...NO_SYMBOL },
              inAmount: '1500000000',
              outAmount: '212345678',
            },
          ],
        }),
      ),
    )
    render(<QuotePage />)
    await pick('Input token', SOL)
    await pick('Output token', NO_SYMBOL)
    await userEvent.type(screen.getByLabelText('Amount'), '1.5')

    await userEvent.click(quoteButton())

    expect(
      await screen.findByText(`Orca Whirlpools: SOL → ${NO_SYMBOL.mint}`),
    ).toBeInTheDocument()
    expect(screen.getByText('Output amount: 212.345678')).toBeInTheDocument()
  })

  it.each([
    'abc',
    '1.2.3',
    '0',
    '.',
    '-1',
    ' 1',
    '1.2345678901',
  ])('SOLANADEXA-14 AC 4: the amount text "%s" shows Amount not valid. and makes no call', async (text) => {
    const api = stubApi(async () => jsonAnswer(200, quoteAnswer()))
    await pageReady('')

    await userEvent.type(screen.getByLabelText('Amount'), text)
    await userEvent.click(quoteButton())

    expect(await screen.findByText('Amount not valid.')).toBeInTheDocument()
    expect(api.quoteCalls()).toHaveLength(0)
    expect(screen.queryAllByRole('list')).toHaveLength(0)
  })

  const errorCases: Array<[string, number, string]> = [
    ['AMOUNT_NOT_VALID', 400, 'Amount not valid.'],
    ['SAME_TOKEN', 400, 'Input and output token are the same.'],
    ['TOKEN_NOT_FOUND', 404, 'Token not found.'],
    ['NO_ROUTE_FOUND', 422, 'No route found between these tokens.'],
    ['NOT_ENOUGH_LIQUIDITY', 422, 'Not enough liquidity for this amount. A smaller amount may work.'],
    ['DATA_TOO_OLD', 503, 'Pool data is too old. Try again in a few seconds.'],
    ['INTERNAL_ERROR', 500, 'Internal error.'],
    ['REQUEST_NOT_VALID', 400, 'Request not valid.'],
  ]

  it.each(errorCases)(
    'SOLANADEXA-14 AC 4: a %s error answer shows its message only, with no route and no amount',
    async (code, status, message) => {
      stubApi(async () => jsonAnswer(status, { error: { code, message } }))
      await pageReady('1.5')

      await userEvent.click(quoteButton())

      expect(await screen.findByText(message)).toBeInTheDocument()
      expect(screen.queryAllByRole('list')).toHaveLength(0)
      expect(screen.queryByText(/^Input amount:/)).not.toBeInTheDocument()
      expect(screen.queryByText(/^Output amount:/)).not.toBeInTheDocument()
      expect(screen.queryByText(/^Data age:/)).not.toBeInTheDocument()
    },
  )

  const noAnswerCases: Array<[string, () => Promise<Response>]> = [
    [
      'a network failure',
      async () => {
        throw new TypeError('Failed to fetch')
      },
    ],
    ['a 502 HTML page', async () => new Response('<html>Bad Gateway</html>', { status: 502 })],
    ['a 200 JSON body that is not a quote body', async () => jsonAnswer(200, { result: 'x' })],
  ]

  it.each(noAnswerCases)(
    'SOLANADEXA-14 AC 9: %s shows only Quote could not be loaded.',
    async (_, answer) => {
      stubApi(answer)
      await pageReady('1.5')

      await userEvent.click(quoteButton())

      expect(await screen.findByText('Quote could not be loaded.')).toBeInTheDocument()
      expect(screen.queryAllByRole('list')).toHaveLength(0)
      expect(screen.queryByText(/^Input amount:/)).not.toBeInTheDocument()
      expect(screen.queryByText(/^Data age:/)).not.toBeInTheDocument()
    },
  )

  it('SOLANADEXA-14 AC 9: the next readable answer replaces Quote could not be loaded.', async () => {
    let readable = false
    stubApi(async () =>
      readable ? jsonAnswer(200, quoteAnswer()) : new Response('<html>Bad Gateway</html>', { status: 502 }),
    )
    await pageReady('1.5')

    await userEvent.click(quoteButton())
    expect(await screen.findByText('Quote could not be loaded.')).toBeInTheDocument()

    readable = true
    await userEvent.click(quoteButton())

    expect(await screen.findByText('Input amount: 1.5')).toBeInTheDocument()
    expect(screen.queryByText('Quote could not be loaded.')).not.toBeInTheDocument()
  })

  it('SOLANADEXA-14 AC 9: a failed amount check replaces Quote could not be loaded. and makes no call', async () => {
    const api = stubApi(async () => new Response('<html>Bad Gateway</html>', { status: 502 }))
    await pageReady('1.5')

    await userEvent.click(quoteButton())
    expect(await screen.findByText('Quote could not be loaded.')).toBeInTheDocument()

    await userEvent.clear(screen.getByLabelText('Amount'))
    await userEvent.type(screen.getByLabelText('Amount'), 'abc')
    await userEvent.click(quoteButton())

    expect(await screen.findByText('Amount not valid.')).toBeInTheDocument()
    expect(screen.queryByText('Quote could not be loaded.')).not.toBeInTheDocument()
    expect(api.quoteCalls()).toHaveLength(1)
  })

  it('technical: shows only the latest answer, and the button stays enabled while a call runs', async () => {
    const first = deferred()
    const second = deferred()
    const queue = [first, second]
    stubApi(async () => {
      const next = queue.shift()
      if (next === undefined) throw new Error('unexpected quote call')
      return next.promise
    })
    await pageReady('1.5')
    const amount = screen.getByLabelText('Amount')

    await userEvent.click(quoteButton())
    expect(quoteButton()).toBeEnabled()
    await userEvent.clear(amount)
    await userEvent.type(amount, '2')
    await userEvent.click(quoteButton())

    await act(async () => {
      second.resolve(jsonAnswer(200, quoteAnswer({ outAmount: '222222222' })))
    })
    expect(screen.getByText('Output amount: 222.222222')).toBeInTheDocument()

    await act(async () => {
      first.resolve(jsonAnswer(200, quoteAnswer({ outAmount: '999999999' })))
    })
    expect(screen.getByText('Output amount: 222.222222')).toBeInTheDocument()
    expect(screen.queryByText('Output amount: 999.999999')).not.toBeInTheDocument()
  })

  it.each([
    [150, '0.2'],
    [250, '0.3'],
    [1150, '1.2'],
  ])(
    'SOLANADEXA-14 AC 3: shows %i ms of data age as %s s, with one rounding rule also at ties',
    async (dataAgeMs, expected) => {
      stubApi(async () => jsonAnswer(200, quoteAnswer({ dataAgeMs })))
      await pageReady('1.5')

      await userEvent.click(quoteButton())

      expect(await screen.findByText(`Data age: ${expected} s`)).toBeInTheDocument()
    },
  )

  it('technical: a pick while a call runs makes its answer old', async () => {
    const first = deferred()
    stubApi(async () => first.promise)
    render(<QuotePage />)
    await pickBoth()
    await userEvent.type(screen.getByLabelText('Amount'), '1.5')

    await userEvent.click(quoteButton())
    await pick('Output token', NO_SYMBOL)

    await act(async () => {
      first.resolve(jsonAnswer(200, quoteAnswer()))
    })

    expect(screen.queryByText('Raydium CLMM: SOL → USDC')).not.toBeInTheDocument()
    expect(screen.queryByText(/^Data age:/)).not.toBeInTheDocument()
  })

  it('technical: a pick clears the shown quote', async () => {
    stubApi(async () => jsonAnswer(200, quoteAnswer()))
    await pageReady('1.5')

    await userEvent.click(quoteButton())
    expect(await screen.findByText('Input amount: 1.5')).toBeInTheDocument()

    await pick('Output token', NO_SYMBOL)

    expect(screen.queryByText('Input amount: 1.5')).not.toBeInTheDocument()
    expect(screen.queryByText(/^Data age:/)).not.toBeInTheDocument()
  })

  it('technical: ignores an older answer that comes after a failed amount check', async () => {
    const first = deferred()
    stubApi(async () => first.promise)
    await pageReady('1.5')
    const amount = screen.getByLabelText('Amount')

    await userEvent.click(quoteButton())
    await userEvent.clear(amount)
    await userEvent.type(amount, 'abc')
    await userEvent.click(quoteButton())
    expect(await screen.findByText('Amount not valid.')).toBeInTheDocument()

    await act(async () => {
      first.resolve(jsonAnswer(200, quoteAnswer()))
    })

    expect(screen.getByText('Amount not valid.')).toBeInTheDocument()
    expect(screen.queryByText('Input amount: 1.5')).not.toBeInTheDocument()
  })
})
