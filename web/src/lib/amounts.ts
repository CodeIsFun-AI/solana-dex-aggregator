// Token units and smallest units (PD-4, architecture.md 9.3, technical-standards.md 12 and 13).
// Never use JavaScript numbers for token amounts: the math is string or BigInt only.

/** The largest amount on the chain: 18,446,744,073,709,551,615 (technical-standards.md 13). */
export const LARGEST_AMOUNT = 18446744073709551615n

/** Digits with at most one dot: `1`, `1.5`, `.5`, and `5.` (architecture.md 9.3). */
const AMOUNT_TEXT = /^(\d+(\.\d*)?|\.\d+)$/

/**
 * Turns token units into the smallest unit as the API takes it, or gives `null`
 * when the text fails a check of architecture.md 9.3: digits with at most one
 * dot, above 0, at most `decimals` decimal places, and not above the largest
 * amount. Examples: `1.5` with 9 decimals is `"1500000000"`; `.5` with 9
 * decimals is `"500000000"`.
 */
export function toSmallestUnit(text: string, decimals: number): string | null {
  if (!AMOUNT_TEXT.test(text)) return null
  const dot = text.indexOf('.')
  const whole = dot === -1 ? text : text.slice(0, dot)
  const fraction = dot === -1 ? '' : text.slice(dot + 1)
  if (fraction.length > decimals) return null
  const digits = `${whole === '' ? '0' : whole}${fraction.padEnd(decimals, '0')}`
  const value = BigInt(digits)
  if (value <= 0n || value > LARGEST_AMOUNT) return null
  return value.toString()
}

/**
 * Turns a smallest unit amount into token units as text: exact, with no
 * rounding and no trailing zeros. Examples: `"1500000000"` with 9 decimals is
 * `1.5`; `"212345678"` with 6 decimals is `212.345678`; `"1"` with 9 decimals
 * is `0.000000001`.
 */
export function fromSmallestUnit(amount: string, decimals: number): string {
  const digits = BigInt(amount).toString()
  if (decimals === 0) return digits
  const padded = digits.padStart(decimals + 1, '0')
  const whole = padded.slice(0, padded.length - decimals)
  const fraction = padded.slice(padded.length - decimals).replace(/0+$/, '')
  return fraction === '' ? whole : `${whole}.${fraction}`
}
