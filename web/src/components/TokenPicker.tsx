// The token picker (architecture.md 9.2, F-03).
import { useId, useRef, useState, type FormEvent } from 'react'
import { searchTokens, type Token } from '../api/tokens'
import { tokenName } from '../lib/tokenName'

const NO_MATCH_TEXT = 'No matching tokens.'
const LOAD_FAILED_TEXT = 'Tokens could not be loaded.'

export interface TokenPickerProps {
  /**
   * Visible name of the search box, given by the page (PD-43). The same text is
   * the box's accessible name, so the parent can tell its two pickers apart.
   */
  label: string
  /** Called with the token (mint, symbol, decimals) when the user clicks a result. */
  onPick: (token: Token) => void
}

/** Search by symbol or address, list the results, and let the user pick one. */
export function TokenPicker({ label, onPick }: TokenPickerProps) {
  const [text, setText] = useState('')
  const [results, setResults] = useState<Token[] | null>(null)
  const [errorMessage, setErrorMessage] = useState<string | null>(null)
  const [loadFailed, setLoadFailed] = useState(false)
  const [picked, setPicked] = useState<Token | null>(null)

  // Ties the visible name to the search box (architecture.md 9.2, PD-43).
  const inputId = useId()

  // Number of the latest search or pick. An older answer is ignored.
  const latest = useRef(0)

  async function search(event: FormEvent) {
    event.preventDefault()
    const mine = ++latest.current
    const outcome = await searchTokens(text)
    if (mine !== latest.current) return
    if (outcome.kind === 'tokens') {
      setResults(outcome.tokens)
      setErrorMessage(null)
      setLoadFailed(false)
    } else if (outcome.kind === 'error') {
      setResults(null)
      setErrorMessage(outcome.message)
      setLoadFailed(false)
    } else {
      setResults(null)
      setErrorMessage(null)
      setLoadFailed(true)
    }
  }

  function pick(token: Token) {
    latest.current++
    setPicked(token)
    setResults(null)
    setErrorMessage(null)
    setLoadFailed(false)
    onPick(token)
  }

  return (
    <div>
      <form onSubmit={(e) => void search(e)}>
        <label htmlFor={inputId}>{label}</label>
        <input
          id={inputId}
          type="text"
          aria-label={label}
          value={text}
          onChange={(e) => setText(e.target.value)}
        />
        <button type="submit">Search</button>
      </form>
      {errorMessage !== null && <p>{errorMessage}</p>}
      {loadFailed && <p>{LOAD_FAILED_TEXT}</p>}
      {results !== null && results.length === 0 && <p>{NO_MATCH_TEXT}</p>}
      {results !== null && results.length > 0 && (
        <ul>
          {results.map((token) => (
            <li key={token.mint}>
              <button type="button" onClick={() => pick(token)}>
                {token.symbol === '' ? token.mint : `${token.symbol} ${token.mint}`}
              </button>
            </li>
          ))}
        </ul>
      )}
      {picked !== null && (
        <p data-testid="picked-token">
          Picked: {tokenName(picked)}
          {picked.symbol !== '' && ` ${picked.mint}`}
        </p>
      )}
    </div>
  )
}
