// The typed call for the token search (architecture.md 8.2).
import { ApiError, apiGet } from './client'

/** A token as architecture.md 8.2 gives it. `symbol` is `""` when the token has none (PD-13). */
export interface Token {
  mint: string
  symbol: string
  decimals: number
}

/** The 200 answer of `GET /api/v1/tokens` (architecture.md 8.2). */
export interface TokenSearchAnswer {
  tokens: Token[]
}

/**
 * The outcome of a token search:
 * a 200 8.2 body, an error body of architecture.md 8.1, or no 8.1 answer
 * (network failure, or an answer that is neither of the two).
 */
export type TokenSearchResult =
  | { kind: 'tokens'; tokens: Token[] }
  | { kind: 'error'; message: string }
  | { kind: 'failed' }

export const TOKENS_PATH = '/api/v1/tokens'

/**
 * Calls `GET /api/v1/tokens?query={text}` and says which of the three outcomes it gave.
 * An error answer (for example `TOKEN_NOT_FOUND`) gives its `message`.
 */
export async function searchTokens(query: string): Promise<TokenSearchResult> {
  let body: unknown
  try {
    body = await apiGet<unknown>(TOKENS_PATH, { query })
  } catch (error) {
    if (error instanceof ApiError) return { kind: 'error', message: error.message }
    return { kind: 'failed' }
  }
  return isTokenSearchAnswer(body) ? { kind: 'tokens', tokens: body.tokens } : { kind: 'failed' }
}

/**
 * True when the body is the 8.2 answer: `tokens` is a list, and each token has a
 * text `mint`, a text `symbol`, and a whole number `decimals` (architecture.md 9.2).
 */
function isTokenSearchAnswer(value: unknown): value is TokenSearchAnswer {
  return isObject(value) && Array.isArray(value.tokens) && value.tokens.every(isToken)
}

/** True for the token form of architecture.md 8.2. */
export function isToken(value: unknown): value is Token {
  return (
    isObject(value) &&
    typeof value.mint === 'string' &&
    typeof value.symbol === 'string' &&
    typeof value.decimals === 'number' &&
    Number.isSafeInteger(value.decimals)
  )
}

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null
}
