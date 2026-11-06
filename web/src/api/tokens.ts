// The typed call for the token search (architecture.md 8.2).
import { apiGet } from './client'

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

export const TOKENS_PATH = '/api/v1/tokens'

/**
 * Calls `GET /api/v1/tokens?query={text}` and returns the tokens in the order of the answer.
 * An error answer (for example `TOKEN_NOT_FOUND`) is thrown as an `ApiError`.
 */
export async function searchTokens(query: string): Promise<Token[]> {
  const answer = await apiGet<TokenSearchAnswer>(TOKENS_PATH, { query })
  return answer.tokens
}
