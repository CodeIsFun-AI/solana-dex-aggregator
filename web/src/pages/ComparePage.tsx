// The comparison page (architecture.md 9.5, SOLANADEXA-15).
import { useId, useRef, useState, type FormEvent } from 'react'
import {
  getComparison,
  type ComparisonAnswer,
  type ComparisonJupiter,
  type ComparisonResult,
  type LimitValue,
} from '../api/compare'
import type { Token } from '../api/tokens'
import { QuoteView } from '../components/QuoteView'
import { TokenPicker } from '../components/TokenPicker'
import { fromSmallestUnit, toSmallestUnit } from '../lib/amounts'
import { hopText } from '../lib/hopText'

/** The page's own text for a failed amount check: the same text as the API (architecture.md 9.5). */
const AMOUNT_NOT_VALID_TEXT = 'Amount not valid.'

/** The fixed text when the call gives no answer in the form of architecture.md 8.1 (PD-33). */
const COMPARISON_NOT_LOADED_TEXT = 'Comparison could not be loaded.'

/** The fixed line under every 200 result (PD-23, SOLANADEXA-15 AC 7). */
const QUICK_SEARCH_TEXT =
  "Jupiter's no-split search is a quick search. It may not find Jupiter's best single route."

/** Two token pickers, an amount field, "Compare", and the view of the latest answer. */
export function ComparePage() {
  const [inputToken, setInputToken] = useState<Token | null>(null)
  const [outputToken, setOutputToken] = useState<Token | null>(null)
  const [amountText, setAmountText] = useState('')
  const [shown, setShown] = useState<ComparisonResult | null>(null)

  // Ties the visible name "Amount" to the amount box (architecture.md 9.5, PD-43).
  const amountId = useId()

  // Number of the latest call or action. An older answer is ignored.
  const latest = useRef(0)

  // "Compare" needs both tokens (PD-42, SOLANADEXA-15 AC 11).
  const bothPicked = inputToken !== null && outputToken !== null

  async function compare(event: FormEvent) {
    event.preventDefault()
    // A missing token never starts a call, also not by the Enter key (9.5).
    if (inputToken === null || outputToken === null) return
    const mine = ++latest.current
    const amount = toSmallestUnit(amountText, inputToken.decimals)
    if (amount === null) {
      setShown({ kind: 'error', message: AMOUNT_NOT_VALID_TEXT })
      return
    }
    const result = await getComparison(inputToken.mint, outputToken.mint, amount)
    if (mine !== latest.current) return
    setShown(result)
  }

  /** A pick changes the tokens: an answer for the old tokens is old, and so is the shown result. */
  function pickWith(setToken: (token: Token) => void) {
    return (token: Token) => {
      latest.current++
      setToken(token)
      setShown(null)
    }
  }

  return (
    <>
      <TokenPicker label="Input token" onPick={pickWith(setInputToken)} />
      <TokenPicker label="Output token" onPick={pickWith(setOutputToken)} />
      <form onSubmit={(e) => void compare(e)}>
        <label htmlFor={amountId}>Amount</label>
        <input
          id={amountId}
          type="text"
          aria-label="Amount"
          value={amountText}
          onChange={(e) => setAmountText(e.target.value)}
        />
        <button type="submit" disabled={!bothPicked}>
          Compare
        </button>
      </form>
      {shown?.kind === 'comparison' && outputToken !== null && (
        <ComparisonView answer={shown.answer} outputToken={outputToken} />
      )}
      {shown?.kind === 'error' && <p>{shown.message}</p>}
      {shown?.kind === 'failed' && <p>{COMPARISON_NOT_LOADED_TEXT}</p>}
    </>
  )
}

/** The 200 view of architecture.md 9.5, in its order: our quote, Jupiter, difference, fixed line. */
function ComparisonView({
  answer,
  outputToken,
}: {
  answer: ComparisonAnswer
  outputToken: Token
}) {
  const { ours, jupiter, difference } = answer
  return (
    <>
      <h2>Our quote</h2>
      {ours.quote !== null && <QuoteView quote={ours.quote} />}
      {ours.error !== null && <p>{ours.error.message}</p>}
      <h2>Jupiter Metis</h2>
      {jupiter.available && <JupiterView jupiter={jupiter} outputToken={outputToken} />}
      {!jupiter.available && jupiter.message !== null && <p>{jupiter.message}</p>}
      {difference !== null && <p>Difference: {difference}</p>}
      <p>{QUICK_SEARCH_TEXT}</p>
    </>
  )
}

/** Jupiter's quote: its hops, its output in the picked output token's units, and the two limits. */
function JupiterView({
  jupiter,
  outputToken,
}: {
  jupiter: ComparisonJupiter
  outputToken: Token
}) {
  return (
    <>
      {jupiter.route !== null && (
        <ul>
          {jupiter.route.map((hop, index) => (
            <li key={`${hop.pool}-${String(index)}`}>{hopText(hop)}</li>
          ))}
        </ul>
      )}
      {jupiter.outAmount !== null && (
        <p>Output amount: {fromSmallestUnit(jupiter.outAmount, outputToken.decimals)}</p>
      )}
      {jupiter.limits !== null && (
        <>
          <p>FR-1 DEXes only: {limitText(jupiter.limits.fr1DexesOnly)}</p>
          <p>No split routes: {limitText(jupiter.limits.noSplitRoutes)}</p>
        </>
      )}
    </>
  )
}

/** The limit value as the page shows it: applied or not applied (PD-24, architecture.md 9.5). */
function limitText(value: LimitValue): string {
  return value === 'APPLIED' ? 'applied' : 'not applied'
}
