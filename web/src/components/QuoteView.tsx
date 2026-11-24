// The view of a found quote (architecture.md 9.3), used by the quote page and the comparison page.
import type { QuoteAnswer } from '../api/quote'
import { fromSmallestUnit } from '../lib/amounts'
import { dataAgeSeconds } from '../lib/dataAge'
import { hopText } from '../lib/hopText'

/** The success view of architecture.md 9.3: the hops, the amounts, and the data age. */
export function QuoteView({ quote }: { quote: QuoteAnswer }) {
  return (
    <>
      <ul>
        {quote.route.map((hop, index) => (
          <li key={`${hop.pool}-${String(index)}`}>{hopText(hop)}</li>
        ))}
      </ul>
      <p>Input amount: {fromSmallestUnit(quote.inAmount, quote.inputToken.decimals)}</p>
      <p>Output amount: {fromSmallestUnit(quote.outAmount, quote.outputToken.decimals)}</p>
      <p>Data age: {dataAgeSeconds(quote.dataAgeMs)} s</p>
    </>
  )
}
