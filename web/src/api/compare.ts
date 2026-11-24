// The typed call for the Jupiter comparison (architecture.md 8.5.3).
import { ApiError, apiGet } from './client'
import { isAmountText, isQuoteAnswer, type QuoteAnswer } from './quote'
import { isToken } from './tokens'

/** A token of Jupiter's route: `symbol` is `""` and `decimals` is `null` when we do not know the mint (8.5.3). */
export interface ComparisonRouteToken {
  mint: string
  symbol: string
  decimals: number | null
}

/** One hop of Jupiter's route, in Jupiter's order; `bps` is the share of the step's input (architecture.md 8.5.3). */
export interface ComparisonJupiterHop {
  dex: string
  pool: string
  input: ComparisonRouteToken
  output: ComparisonRouteToken
  inAmount: string
  outAmount: string
  bps: number
}

/** Applied or not applied: the two values of a limit (architecture.md 8.5.1). */
export type LimitValue = 'APPLIED' | 'NOT_APPLIED'

/** The two limits of PD-24 (architecture.md 8.5.3). */
export interface ComparisonLimits {
  fr1DexesOnly: LimitValue
  noSplitRoutes: LimitValue
}

/**
 * Jupiter's side of the comparison (architecture.md 8.5.3). A not-available answer
 * has no amounts, route, or limits, and gives its message only.
 */
export interface ComparisonJupiter {
  name: string
  available: boolean
  message: string | null
  inAmount: string | null
  outAmount: string | null
  route: ComparisonJupiterHop[] | null
  limits: ComparisonLimits | null
}

/** Our side: exactly one of `quote` and `error` is not `null` (architecture.md 8.5.3). */
export interface ComparisonOurs {
  quote: QuoteAnswer | null
  error: { code: string; message: string } | null
}

/** The 200 answer of `GET /api/v1/compare` (architecture.md 8.5.3). */
export interface ComparisonAnswer {
  ours: ComparisonOurs
  jupiter: ComparisonJupiter
  difference: string | null
}

/**
 * The outcome of a comparison call:
 * a 200 8.5.3 comparison body, an error body of architecture.md 8.1, or no 8.1
 * answer (network failure, or an answer that is neither of the two).
 */
export type ComparisonResult =
  | { kind: 'comparison'; answer: ComparisonAnswer }
  | { kind: 'error'; message: string }
  | { kind: 'failed' }

export const COMPARE_PATH = '/api/v1/compare'

/**
 * Calls `GET /api/v1/compare` with the two mints and the amount in the smallest
 * unit, and says which of the three outcomes it gave.
 */
export async function getComparison(
  inputMint: string,
  outputMint: string,
  amount: string,
): Promise<ComparisonResult> {
  let body: unknown
  try {
    body = await apiGet<unknown>(COMPARE_PATH, { inputMint, outputMint, amount })
  } catch (error) {
    if (error instanceof ApiError) return { kind: 'error', message: error.message }
    return { kind: 'failed' }
  }
  return isComparisonAnswer(body) ? { kind: 'comparison', answer: body } : { kind: 'failed' }
}

/** True when the body is the 8.5.3 comparison body. */
function isComparisonAnswer(value: unknown): value is ComparisonAnswer {
  return (
    isObject(value) &&
    isOurs(value.ours) &&
    isJupiter(value.jupiter) &&
    (value.difference === null || typeof value.difference === 'string')
  )
}

/** True when exactly one of `quote` and `error` is not `null` and each has its form. */
function isOurs(value: unknown): value is ComparisonOurs {
  if (!isObject(value)) return false
  const quote = value.quote
  const error = value.error
  const oneOfThem = (quote === null) !== (error === null)
  return (
    oneOfThem &&
    (quote === null || isQuoteAnswer(quote)) &&
    (error === null || isErrorBody(error))
  )
}

function isErrorBody(value: unknown): value is { code: string; message: string } {
  return isObject(value) && typeof value.code === 'string' && typeof value.message === 'string'
}

/** True for an available answer with its amounts, route, and limits, or a not-available one with its message. */
function isJupiter(value: unknown): value is ComparisonJupiter {
  if (!isObject(value) || typeof value.name !== 'string' || typeof value.available !== 'boolean') {
    return false
  }
  if (value.available) {
    return (
      value.message === null &&
      isAmountText(value.inAmount) &&
      isAmountText(value.outAmount) &&
      Array.isArray(value.route) &&
      value.route.every(isJupiterHop) &&
      isLimits(value.limits)
    )
  }
  return (
    typeof value.message === 'string' &&
    value.inAmount === null &&
    value.outAmount === null &&
    value.route === null &&
    value.limits === null
  )
}

function isJupiterHop(value: unknown): value is ComparisonJupiterHop {
  return (
    isObject(value) &&
    typeof value.dex === 'string' &&
    typeof value.pool === 'string' &&
    isRouteToken(value.input) &&
    isRouteToken(value.output) &&
    isAmountText(value.inAmount) &&
    isAmountText(value.outAmount) &&
    typeof value.bps === 'number' &&
    Number.isSafeInteger(value.bps)
  )
}

/** The token form of a route: the 8.2 form, or the same with `decimals` `null` for a mint we do not know. */
function isRouteToken(value: unknown): value is ComparisonRouteToken {
  return (
    isToken(value) ||
    (isObject(value) &&
      typeof value.mint === 'string' &&
      typeof value.symbol === 'string' &&
      value.decimals === null)
  )
}

function isLimits(value: unknown): value is ComparisonLimits {
  return (
    isObject(value) && isLimitValue(value.fr1DexesOnly) && isLimitValue(value.noSplitRoutes)
  )
}

function isLimitValue(value: unknown): value is LimitValue {
  return value === 'APPLIED' || value === 'NOT_APPLIED'
}

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null
}
