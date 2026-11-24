// The display name of a token (PD-13).
import type { Token } from '../api/tokens'

/** The symbol, or the mint when the symbol is empty (PD-13). */
export function tokenName(token: Pick<Token, 'mint' | 'symbol'>): string {
  return token.symbol === '' ? token.mint : token.symbol
}
