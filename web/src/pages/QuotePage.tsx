// The quote page (architecture.md 9.3, F-05, SOLANADEXA-44).
import { useId, useRef, useState, type FormEvent } from 'react'
import { getQuote, type QuoteResult } from '../api/quote'
import type { Token } from '../api/tokens'
import { QuoteView } from '../components/QuoteView'
import { TokenPicker } from '../components/TokenPicker'
import { toSmallestUnit } from '../lib/amounts'

/** The page's own text for a failed amount check: the same text as the API (architecture.md 9.3). */
const AMOUNT_NOT_VALID_TEXT = 'Amount not valid.'

/** The fixed text when the call gives no answer in the form of architecture.md 8.1 (PD-33). */
const QUOTE_NOT_LOADED_TEXT = 'Quote could not be loaded.'

/** Two token pickers, an amount field, "Get quote", and the view of the latest answer. */
export function QuotePage() {
  const [inputToken, setInputToken] = useState<Token | null>(null)
  const [outputToken, setOutputToken] = useState<Token | null>(null)
  const [amountText, setAmountText] = useState('')
  const [shown, setShown] = useState<QuoteResult | null>(null)

  // Ties the visible name "Amount" to the amount box (architecture.md 9.3, PD-43).
  const amountId = useId()

  // Number of the latest call or action. An older answer is ignored.
  const latest = useRef(0)

  // "Get quote" needs both tokens (PD-42, SOLANADEXA-14 AC 10).
  const bothPicked = inputToken !== null && outputToken !== null

  async function askForQuote(event: FormEvent) {
    event.preventDefault()
    // A missing token never starts a call, also not by the Enter key (9.3).
    if (inputToken === null || outputToken === null) return
    const mine = ++latest.current
    const amount = toSmallestUnit(amountText, inputToken.decimals)
    if (amount === null) {
      setShown({ kind: 'error', message: AMOUNT_NOT_VALID_TEXT })
      return
    }
    const result = await getQuote(inputToken.mint, outputToken.mint, amount)
    if (mine !== latest.current) return
    setShown(result)
  }

  /** A pick changes the tokens: an answer for the old tokens is old, and so is the shown quote. */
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
      <form onSubmit={(e) => void askForQuote(e)}>
        <label htmlFor={amountId}>Amount</label>
        <input
          id={amountId}
          type="text"
          aria-label="Amount"
          value={amountText}
          onChange={(e) => setAmountText(e.target.value)}
        />
        <button type="submit" disabled={!bothPicked}>
          Get quote
        </button>
      </form>
      {shown?.kind === 'quote' && <QuoteView quote={shown.quote} />}
      {shown?.kind === 'error' && <p>{shown.message}</p>}
      {shown?.kind === 'failed' && <p>{QUOTE_NOT_LOADED_TEXT}</p>}
    </>
  )
}
