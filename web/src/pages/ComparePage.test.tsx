import { act, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { COMPARE_PATH, type ComparisonAnswer, type ComparisonJupiter } from '../api/compare'
import type { QuoteAnswer } from '../api/quote'
import { TOKENS_PATH, type Token } from '../api/tokens'
import { ComparePage } from './ComparePage'

// Tests of the comparison page (architecture.md 9.5, SOLANADEXA-15) with the API faked.

const USDC: Token = { mint: 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v', symbol: 'USDC', decimals: 6 }
const SOL: Token = { mint: 'So11111111111111111111111111111111111111112', symbol: 'SOL', decimals: 9 }
const NO_SYMBOL: Token = { mint: 'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB', symbol: '', decimals: 6 }
const ALL_TOKENS = [USDC, SOL, NO_SYMBOL]

const QUICK_SEARCH_TEXT =
  "Jupiter's no-split search is a quick search. It may not find Jupiter's best single route."

function jsonAnswer(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
}

function oursQuote(overrides: Partial<QuoteAnswer> = {}): QuoteAnswer {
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

function jupiterQuote(overrides: Partial<ComparisonJupiter> = {}): ComparisonJupiter {
  return {
    name: 'Jupiter Metis',
    available: true,
    message: null,
    inAmount: '1500000000',
    outAmount: '212300000',
    route: [
      {
        dex: 'Whirlpool',
        pool: 'JPOOL',
        input: { ...SOL },
        output: { ...USDC },
        inAmount: '1500000000',
        outAmount: '212300000',
        bps: 10000,
      },
    ],
    limits: { fr1DexesOnly: 'APPLIED', noSplitRoutes: 'APPLIED' },
    ...overrides,
  }
}

function comparisonAnswer(overrides: Partial<ComparisonAnswer> = {}): ComparisonAnswer {
  return {
    ours: { quote: oursQuote(), error: null },
    jupiter: jupiterQuote(),
    difference: '+0.02 %',
    ...overrides,
  }
}

/** A stubbed `fetch`: the token search gives every token, the comparison call goes to `comparison`. */
function stubApi(comparison: (url: string) => Promise<Response>) {
  const calls: string[] = []
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      calls.push(url)
      if (url.startsWith(TOKENS_PATH)) return jsonAnswer(200, { tokens: ALL_TOKENS })
      return comparison(url)
    }),
  )
  return {
    comparisonCalls: () => calls.filter((url) => url.startsWith(COMPARE_PATH)),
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

function compareButton() {
  return screen.getByRole('button', { name: 'Compare' })
}

/** The page with both tokens picked and the given amount typed. */
async function pageReady(amount: string) {
  render(<ComparePage />)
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

/** Checks the heading of SOLANADEXA-15 AC 13: once, same level as "Jupiter Metis", before `part` and before it. */
function expectOurQuoteHeading(...parts: HTMLElement[]) {
  const heading = screen.getByRole('heading', { name: 'Our quote' })
  expect(screen.getAllByRole('heading', { name: 'Our quote' })).toHaveLength(1)
  const jupiterHeading = screen.getByRole('heading', { name: 'Jupiter Metis' })
  expect(heading.tagName).toBe(jupiterHeading.tagName)
  for (const part of [...parts, jupiterHeading]) {
    expect(heading.compareDocumentPosition(part) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  }
}

describe('ComparePage (architecture.md 9.5)', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('SOLANADEXA-15 AC 12: the three boxes show their names before any pick and after both picks', async () => {
    stubApi(async () => jsonAnswer(200, comparisonAnswer()))
    render(<ComparePage />)

    expectVisibleBoxNames()
    await pickBoth()
    expectVisibleBoxNames()
  })

  it('SOLANADEXA-15 AC 12: each token box keeps its own name after the other token is picked', async () => {
    stubApi(async () => jsonAnswer(200, comparisonAnswer()))
    render(<ComparePage />)

    await pick('Input token', SOL)
    expectVisibleBoxNames()
    await pick('Output token', USDC)
    expectVisibleBoxNames()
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
    'SOLANADEXA-15 AC 11: with %s, "Compare" is disabled, Enter makes no call, and no message appears',
    async (_, setUp) => {
      const api = stubApi(async () => jsonAnswer(200, comparisonAnswer()))
      render(<ComparePage />)
      await setUp()

      expect(compareButton()).toBeDisabled()
      await userEvent.type(screen.getByLabelText('Amount'), '1.5{Enter}')

      expect(api.comparisonCalls()).toHaveLength(0)
      expect(screen.queryByText('Amount not valid.')).not.toBeInTheDocument()
      expect(screen.queryByText('Comparison could not be loaded.')).not.toBeInTheDocument()
    },
  )

  it('SOLANADEXA-15 AC 11: with both tokens picked the button is enabled, and an empty amount shows Amount not valid. with no call', async () => {
    const api = stubApi(async () => jsonAnswer(200, comparisonAnswer()))
    render(<ComparePage />)
    await pickBoth()

    expect(compareButton()).toBeEnabled()
    await userEvent.click(compareButton())

    expect(await screen.findByText('Amount not valid.')).toBeInTheDocument()
    expect(api.comparisonCalls()).toHaveLength(0)
  })

  it('SOLANADEXA-15 AC 11: with both tokens picked and a good amount, "Compare" calls the API', async () => {
    const api = stubApi(async () => jsonAnswer(200, comparisonAnswer()))
    await pageReady('1.5')

    expect(compareButton()).toBeEnabled()
    await userEvent.click(compareButton())

    expect(await screen.findByText('Jupiter Metis')).toBeInTheDocument()
    expect(api.comparisonCalls()).toEqual([
      `${COMPARE_PATH}?inputMint=${SOL.mint}&outputMint=${USDC.mint}&amount=1500000000`,
    ])
  })

  it('SOLANADEXA-15 AC 1, 2, 3, 7: shows our quote, Jupiter Metis with hops, output and both applied limits, the difference, and the fixed line', async () => {
    stubApi(async () => jsonAnswer(200, comparisonAnswer()))
    await pageReady('1.5')

    await userEvent.click(compareButton())

    // Our quote: the same display as the quote page.
    expect(await screen.findByText('Raydium CLMM: SOL → USDC')).toBeInTheDocument()
    expect(screen.getByText('Input amount: 1.5')).toBeInTheDocument()
    expect(screen.getByText('Output amount: 212.345678')).toBeInTheDocument()
    expect(screen.getByText('Data age: 2.3 s')).toBeInTheDocument()

    // Jupiter Metis, with visible hops and its output in the picked output token's units.
    expect(screen.getByRole('heading', { name: 'Jupiter Metis' })).toBeInTheDocument()
    expect(screen.getByText('Whirlpool: SOL → USDC')).toBeInTheDocument()
    expect(screen.getByText('Output amount: 212.3')).toBeInTheDocument()
    expect(screen.getByText('FR-1 DEXes only: applied')).toBeInTheDocument()
    expect(screen.getByText('No split routes: applied')).toBeInTheDocument()

    // The difference and the fixed quick-search line.
    expect(screen.getByText('Difference: +0.02 %')).toBeInTheDocument()
    expect(screen.getByText(QUICK_SEARCH_TEXT)).toBeInTheDocument()

    // No pass, fail, or verdict text (AC 4).
    expect(screen.queryByText(/pass|fail|verdict/i)).not.toBeInTheDocument()
  })

  const JUPITER_NOT_AVAILABLE = jupiterQuote({
    available: false,
    message: 'Jupiter quote not available.',
    inAmount: null,
    outAmount: null,
    route: null,
    limits: null,
  })

  const ourReason = {
    quote: null,
    error: { code: 'NO_ROUTE_FOUND', message: 'No route found between these tokens.' },
  }

  // The four 200 cases of SOLANADEXA-15 AC 13, with the texts that must come after the heading.
  const headingCases: Array<[string, () => ComparisonAnswer, string[]]> = [
    [
      'ours.quote and a Jupiter quote',
      () => comparisonAnswer(),
      ['Raydium CLMM: SOL → USDC', 'Output amount: 212.345678'],
    ],
    [
      'ours.quote and Jupiter quote not available.',
      () => comparisonAnswer({ jupiter: JUPITER_NOT_AVAILABLE, difference: null }),
      ['Raydium CLMM: SOL → USDC', 'Output amount: 212.345678'],
    ],
    [
      'ours.error and a Jupiter quote',
      () => comparisonAnswer({ ours: ourReason, difference: null }),
      ['No route found between these tokens.'],
    ],
    [
      'ours.error and Jupiter quote not available.',
      () => comparisonAnswer({ ours: ourReason, jupiter: JUPITER_NOT_AVAILABLE, difference: null }),
      ['No route found between these tokens.'],
    ],
  ]

  it.each(headingCases)(
    'SOLANADEXA-15 AC 13: with %s, the heading "Our quote" is shown once, above our part and before "Jupiter Metis"',
    async (_, answer, ourParts) => {
      stubApi(async () => jsonAnswer(200, answer()))
      await pageReady('1.5')

      await userEvent.click(compareButton())

      const parts: HTMLElement[] = []
      for (const text of ourParts) parts.push(await screen.findByText(text))
      expectOurQuoteHeading(...parts)
    },
  )

  it.each([
    ['AMOUNT_NOT_VALID', 'Amount not valid.'],
    ['SAME_TOKEN', 'Input and output token are the same.'],
  ])('SOLANADEXA-15 AC 13: a 400 answer (%s) shows no "Our quote" heading', async (code, message) => {
    stubApi(async () => jsonAnswer(400, { error: { code, message } }))
    await pageReady('1.5')

    await userEvent.click(compareButton())

    expect(await screen.findByText(message)).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Our quote' })).not.toBeInTheDocument()
  })

  it('SOLANADEXA-15 AC 13: a 500 answer shows no "Our quote" heading', async () => {
    stubApi(async () =>
      jsonAnswer(500, { error: { code: 'INTERNAL_ERROR', message: 'Internal error.' } }),
    )
    await pageReady('1.5')

    await userEvent.click(compareButton())

    expect(await screen.findByText('Internal error.')).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Our quote' })).not.toBeInTheDocument()
  })

  it('SOLANADEXA-15 AC 3: a limit that is not applied shows "not applied" and Jupiter\'s quote is still shown', async () => {
    stubApi(async () =>
      jsonAnswer(
        200,
        comparisonAnswer({
          jupiter: jupiterQuote({
            limits: { fr1DexesOnly: 'NOT_APPLIED', noSplitRoutes: 'APPLIED' },
          }),
        }),
      ),
    )
    await pageReady('1.5')

    await userEvent.click(compareButton())

    expect(await screen.findByText('FR-1 DEXes only: not applied')).toBeInTheDocument()
    expect(screen.getByText('No split routes: applied')).toBeInTheDocument()
    expect(screen.getByText('Whirlpool: SOL → USDC')).toBeInTheDocument()
    expect(screen.getByText('Output amount: 212.3')).toBeInTheDocument()
  })

  it('SOLANADEXA-15 AC 5: a not-available Jupiter quote shows our quote and its message only, with no limits and no difference', async () => {
    stubApi(async () =>
      jsonAnswer(
        200,
        comparisonAnswer({
          jupiter: jupiterQuote({
            available: false,
            message: 'Jupiter quote not available.',
            inAmount: null,
            outAmount: null,
            route: null,
            limits: null,
          }),
          difference: null,
        }),
      ),
    )
    await pageReady('1.5')

    await userEvent.click(compareButton())

    expect(await screen.findByText('Input amount: 1.5')).toBeInTheDocument()
    expect(screen.getByText('Jupiter quote not available.')).toBeInTheDocument()
    expect(screen.queryByText(/^FR-1 DEXes only:/)).not.toBeInTheDocument()
    expect(screen.queryByText(/^No split routes:/)).not.toBeInTheDocument()
    expect(screen.queryByText(/^Difference:/)).not.toBeInTheDocument()
    // The fixed quick-search line still comes under every 200 result (AC 7).
    expect(screen.getByText(QUICK_SEARCH_TEXT)).toBeInTheDocument()
  })

  it('SOLANADEXA-15 AC 6: with ours.error the page shows our message and Jupiter\'s part, and no difference', async () => {
    stubApi(async () =>
      jsonAnswer(
        200,
        comparisonAnswer({
          ours: {
            quote: null,
            error: { code: 'NO_ROUTE_FOUND', message: 'No route found between these tokens.' },
          },
          difference: null,
        }),
      ),
    )
    await pageReady('1.5')

    await userEvent.click(compareButton())

    expect(await screen.findByText('No route found between these tokens.')).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: 'Jupiter Metis' })).toBeInTheDocument()
    expect(screen.getByText('Whirlpool: SOL → USDC')).toBeInTheDocument()
    expect(screen.queryByText(/^Input amount:/)).not.toBeInTheDocument()
    expect(screen.queryByText(/^Difference:/)).not.toBeInTheDocument()
  })

  it('SOLANADEXA-15 AC 6: a 400 answer shows only its message, with no Jupiter part and no quick-search line', async () => {
    stubApi(async () =>
      jsonAnswer(400, {
        error: { code: 'SAME_TOKEN', message: 'Input and output token are the same.' },
      }),
    )
    await pageReady('1.5')

    await userEvent.click(compareButton())

    expect(await screen.findByText('Input and output token are the same.')).toBeInTheDocument()
    expect(screen.queryByText('Jupiter Metis')).not.toBeInTheDocument()
    expect(screen.queryByText(QUICK_SEARCH_TEXT)).not.toBeInTheDocument()
    expect(screen.queryAllByRole('list')).toHaveLength(0)
  })

  it('SOLANADEXA-15 AC 2: a difference of null shows no difference line', async () => {
    stubApi(async () => jsonAnswer(200, comparisonAnswer({ difference: null })))
    await pageReady('1.5')

    await userEvent.click(compareButton())

    expect(await screen.findByText('Jupiter Metis')).toBeInTheDocument()
    expect(screen.queryByText(/^Difference:/)).not.toBeInTheDocument()
  })

  it.each([
    ['abc'],
    ['0'],
    ['1.2345678901'],
  ])('technical: the amount text "%s" shows Amount not valid. and makes no call', async (text) => {
    const api = stubApi(async () => jsonAnswer(200, comparisonAnswer()))
    await pageReady('')

    await userEvent.type(screen.getByLabelText('Amount'), text)
    await userEvent.click(compareButton())

    expect(await screen.findByText('Amount not valid.')).toBeInTheDocument()
    // SOLANADEXA-15 AC 13: the page's own amount message shows no "Our quote" heading.
    expect(screen.queryByRole('heading', { name: 'Our quote' })).not.toBeInTheDocument()
    expect(api.comparisonCalls()).toHaveLength(0)
  })

  it('technical: shows a Jupiter route token with no symbol by its mint', async () => {
    stubApi(async () =>
      jsonAnswer(
        200,
        comparisonAnswer({
          jupiter: jupiterQuote({
            route: [
              {
                dex: 'Orca Whirlpools',
                pool: 'JPOOL2',
                input: { ...SOL },
                output: { mint: NO_SYMBOL.mint, symbol: '', decimals: null },
                inAmount: '1500000000',
                outAmount: '212300000',
                bps: 10000,
              },
            ],
          }),
        }),
      ),
    )
    await pageReady('1.5')

    await userEvent.click(compareButton())

    expect(await screen.findByText(`Orca Whirlpools: SOL → ${NO_SYMBOL.mint}`)).toBeInTheDocument()
  })

  const noAnswerCases: Array<[string, () => Promise<Response>]> = [
    [
      'a network failure',
      async () => {
        throw new TypeError('Failed to fetch')
      },
    ],
    ['a 502 HTML page', async () => new Response('<html>Bad Gateway</html>', { status: 502 })],
    ['a 200 JSON body that is not a comparison body', async () => jsonAnswer(200, { result: 'x' })],
  ]

  it.each(noAnswerCases)(
    'SOLANADEXA-15 AC 10: %s shows only Comparison could not be loaded.',
    async (_, answer) => {
      stubApi(answer)
      await pageReady('1.5')

      await userEvent.click(compareButton())

      expect(await screen.findByText('Comparison could not be loaded.')).toBeInTheDocument()
      expect(screen.queryByText('Jupiter Metis')).not.toBeInTheDocument()
      expect(screen.queryByRole('heading', { name: 'Our quote' })).not.toBeInTheDocument()
      expect(screen.queryByText(QUICK_SEARCH_TEXT)).not.toBeInTheDocument()
      expect(screen.queryAllByRole('list')).toHaveLength(0)
    },
  )

  it('SOLANADEXA-15 AC 10: the next readable answer replaces Comparison could not be loaded.', async () => {
    let readable = false
    stubApi(async () =>
      readable ? jsonAnswer(200, comparisonAnswer()) : new Response('<html>Bad Gateway</html>', { status: 502 }),
    )
    await pageReady('1.5')

    await userEvent.click(compareButton())
    expect(await screen.findByText('Comparison could not be loaded.')).toBeInTheDocument()

    readable = true
    await userEvent.click(compareButton())

    expect(await screen.findByText('Input amount: 1.5')).toBeInTheDocument()
    expect(screen.queryByText('Comparison could not be loaded.')).not.toBeInTheDocument()
  })

  it('SOLANADEXA-15 AC 10: a failed amount check replaces Comparison could not be loaded. and makes no call', async () => {
    const api = stubApi(async () => new Response('<html>Bad Gateway</html>', { status: 502 }))
    await pageReady('1.5')

    await userEvent.click(compareButton())
    expect(await screen.findByText('Comparison could not be loaded.')).toBeInTheDocument()

    await userEvent.clear(screen.getByLabelText('Amount'))
    await userEvent.type(screen.getByLabelText('Amount'), 'abc')
    await userEvent.click(compareButton())

    expect(await screen.findByText('Amount not valid.')).toBeInTheDocument()
    expect(screen.queryByText('Comparison could not be loaded.')).not.toBeInTheDocument()
    expect(api.comparisonCalls()).toHaveLength(1)
  })

  it('technical: shows only the latest answer, and the button stays enabled while a call runs', async () => {
    const first = deferred()
    const second = deferred()
    const queue = [first, second]
    stubApi(async () => {
      const next = queue.shift()
      if (next === undefined) throw new Error('unexpected comparison call')
      return next.promise
    })
    await pageReady('1.5')
    const amount = screen.getByLabelText('Amount')

    await userEvent.click(compareButton())
    expect(compareButton()).toBeEnabled()
    await userEvent.clear(amount)
    await userEvent.type(amount, '2')
    await userEvent.click(compareButton())

    await act(async () => {
      second.resolve(jsonAnswer(200, comparisonAnswer({ difference: '+0.05 %' })))
    })
    expect(screen.getByText('Difference: +0.05 %')).toBeInTheDocument()

    await act(async () => {
      first.resolve(jsonAnswer(200, comparisonAnswer({ difference: '+9.99 %' })))
    })
    expect(screen.getByText('Difference: +0.05 %')).toBeInTheDocument()
    expect(screen.queryByText('Difference: +9.99 %')).not.toBeInTheDocument()
  })

  it('technical: a pick while a call runs makes its answer old', async () => {
    const first = deferred()
    stubApi(async () => first.promise)
    render(<ComparePage />)
    await pickBoth()
    await userEvent.type(screen.getByLabelText('Amount'), '1.5')

    await userEvent.click(compareButton())
    await pick('Output token', NO_SYMBOL)

    await act(async () => {
      first.resolve(jsonAnswer(200, comparisonAnswer()))
    })

    expect(screen.queryByText('Jupiter Metis')).not.toBeInTheDocument()
    expect(screen.queryByText(/^Input amount:/)).not.toBeInTheDocument()
  })

  it('technical: a pick clears the shown result', async () => {
    stubApi(async () => jsonAnswer(200, comparisonAnswer()))
    await pageReady('1.5')

    await userEvent.click(compareButton())
    expect(await screen.findByText('Input amount: 1.5')).toBeInTheDocument()

    await pick('Output token', NO_SYMBOL)

    expect(screen.queryByText('Input amount: 1.5')).not.toBeInTheDocument()
    expect(screen.queryByText('Jupiter Metis')).not.toBeInTheDocument()
  })

  it('technical: ignores an older answer that comes after a failed amount check', async () => {
    const first = deferred()
    stubApi(async () => first.promise)
    await pageReady('1.5')
    const amount = screen.getByLabelText('Amount')

    await userEvent.click(compareButton())
    await userEvent.clear(amount)
    await userEvent.type(amount, 'abc')
    await userEvent.click(compareButton())
    expect(await screen.findByText('Amount not valid.')).toBeInTheDocument()

    await act(async () => {
      first.resolve(jsonAnswer(200, comparisonAnswer()))
    })

    expect(screen.getByText('Amount not valid.')).toBeInTheDocument()
    expect(screen.queryByText('Jupiter Metis')).not.toBeInTheDocument()
  })
})
