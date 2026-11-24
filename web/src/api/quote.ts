// The typed call for the quote (architecture.md 8.3).
import { ApiError, apiGet } from './client'

/** A token as the 8.3 answer gives it, in the token form of 8.2. */
export interface QuoteToken {
  mint: string
  symbol: string
  decimals: number
}

/** One hop of the route (architecture.md 8.3). */
export interface QuoteHop {
  dex: string
  pool: string
  input: QuoteToken
  output: QuoteToken
  inAmount: string
  outAmount: string
}

/** The 200 answer of `GET /api/v1/quote` (architecture.md 8.3). */
export interface QuoteAnswer {
  inputToken: QuoteToken
  outputToken: QuoteToken
  inAmount: string
  outAmount: string
  dataAgeMs: number
  route: QuoteHop[]
}

/**
 * The outcome of a quote call:
 * a 200 8.3 body, an error body of architecture.md 8.1, or no 8.1 answer
 * (network failure, or an answer that is neither of the two).
 */
export type QuoteResult =
  | { kind: 'quote'; quote: QuoteAnswer }
  | { kind: 'error'; message: string }
  | { kind: 'failed' }

export const QUOTE_PATH = '/api/v1/quote'

/**
 * Calls `GET /api/v1/quote` with the two mints and the amount in the smallest
 * unit, and says which of the three outcomes it gave.
 */
export async function getQuote(
  inputMint: string,
  outputMint: string,
  amount: string,
): Promise<QuoteResult> {
  let body: unknown
  try {
    body = await apiGet<unknown>(QUOTE_PATH, { inputMint, outputMint, amount })
  } catch (error) {
    if (error instanceof ApiError) return { kind: 'error', message: error.message }
    return { kind: 'failed' }
  }
  return isQuoteAnswer(body) ? { kind: 'quote', quote: body } : { kind: 'failed' }
}

/** True when the body is the 8.3 success body: the tokens, the amounts, the time, and the route. */
function isQuoteAnswer(value: unknown): value is QuoteAnswer {
  return (
    isObject(value) &&
    isToken(value.inputToken) &&
    isToken(value.outputToken) &&
    isAmountText(value.inAmount) &&
    isAmountText(value.outAmount) &&
    isWholeNumber(value.dataAgeMs) &&
    value.dataAgeMs >= 0 &&
    Array.isArray(value.route) &&
    value.route.every(isQuoteHop)
  )
}

function isQuoteHop(value: unknown): value is QuoteHop {
  return (
    isObject(value) &&
    typeof value.dex === 'string' &&
    typeof value.pool === 'string' &&
    isToken(value.input) &&
    isToken(value.output) &&
    isAmountText(value.inAmount) &&
    isAmountText(value.outAmount)
  )
}

function isToken(value: unknown): value is QuoteToken {
  return (
    isObject(value) &&
    typeof value.mint === 'string' &&
    typeof value.symbol === 'string' &&
    typeof value.decimals === 'number' &&
    Number.isSafeInteger(value.decimals)
  )
}

/** An amount is a JSON string of digits, in the smallest unit (technical-standards.md 13). */
function isAmountText(value: unknown): value is string {
  return typeof value === 'string' && /^\d+$/.test(value)
}

function isWholeNumber(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value)
}

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null
}
