// The visible text of one route hop (architecture.md 9.3), used by the quote page and the comparison page.
import { tokenName } from './tokenName'

/** What a hop must give to be shown: the DEX name and the two tokens. */
export interface ShownHop {
  dex: string
  input: { mint: string; symbol: string }
  output: { mint: string; symbol: string }
}

/** One hop: the DEX name, then token in → token out, by symbol or by mint (architecture.md 9.3). */
export function hopText(hop: ShownHop): string {
  return `${hop.dex}: ${tokenName(hop.input)} → ${tokenName(hop.output)}`
}
