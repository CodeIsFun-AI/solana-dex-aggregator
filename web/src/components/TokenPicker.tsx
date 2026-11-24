// The token picker (architecture.md 9.2, F-03).
import { useRef, useState, type FormEvent } from 'react'
import { searchTokens, type Token } from '../api/tokens'

const NO_MATCH_TEXT = 'No matching tokens.'
const LOAD_FAILED_TEXT = 'Tokens could not be loaded.'

export interface TokenPickerProps {
  /** Label of the input, so the parent can tell its two pickers apart. */
  label: string
  /** Called with the token (mint, symbol, decimals) when the user clicks a result. */
  onPick: (token: Token) => void
}

/** The symbol, or the mint when the symbol is empty (PD-13). */
function nameOf(token: Token): string {
  return token.symbol === '' ? token.mint : token.symbol
}

/** Search by symbol or address, list the results, and let the user pick one. */
export function TokenPicker({ label, onPick }: TokenPickerProps) {
  const [text, setText] = useState('')
  const [results, setResults] = useState<Token[] | null>(null)
  const [errorMessage, setErrorMessage] = useState<string | null>(null)
  const [loadFailed, setLoadFailed] = useState(false)
  const [picked, setPicked] = useState<Token | null>(null)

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
        <input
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
          Picked: {nameOf(picked)}
          {picked.symbol !== '' && ` ${picked.mint}`}
        </p>
      )}
    </div>
  )
}
