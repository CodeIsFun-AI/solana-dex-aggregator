import { describe, expect, it } from 'vitest'
import { fromSmallestUnit, LARGEST_AMOUNT, toSmallestUnit } from './amounts'

// Unit tests of the amount conversion (PD-4, architecture.md 9.3, technical-standards.md 13).

describe('toSmallestUnit (architecture.md 9.3)', () => {
  it('keeps an amount with no decimals as it is', () => {
    expect(toSmallestUnit('1500', 0)).toBe('1500')
  })

  it('turns token units into the smallest unit with 9 decimals', () => {
    expect(toSmallestUnit('1.5', 9)).toBe('1500000000')
  })

  it('turns token units into the smallest unit with 6 decimals', () => {
    expect(toSmallestUnit('212.345678', 6)).toBe('212345678')
  })

  it('accepts the largest amount and refuses one more', () => {
    expect(toSmallestUnit(LARGEST_AMOUNT.toString(), 0)).toBe(LARGEST_AMOUNT.toString())
    expect(toSmallestUnit('18446744073709551616', 0)).toBeNull()
    expect(toSmallestUnit('18446744073709551615', 9)).toBeNull()
  })

  it.each([
    ['.5', 9, '500000000'],
    ['5.', 9, '5000000000'],
    ['.000000001', 9, '1'],
    ['0001.5', 9, '1500000000'],
  ])('accepts the text %s with %i decimals as %s', (text, decimals, expected) => {
    expect(toSmallestUnit(text, decimals)).toBe(expected)
  })

  it.each([
    ['', 9],
    ['.', 9],
    ['1.2.3', 9],
    ['-1', 9],
    ['+1', 9],
    [' 1', 9],
    ['1 ', 9],
    ['1,5', 9],
    ['abc', 9],
    ['1e9', 9],
    ['0', 9],
    ['0.0', 9],
    ['00.000000000', 9],
    ['0.000', 9],
    ['1.2345678', 6],
    ['1.2345678901', 9],
  ])('refuses the text %s with %i decimals', (text, decimals) => {
    expect(toSmallestUnit(text, decimals)).toBeNull()
  })
})

describe('fromSmallestUnit (architecture.md 9.3)', () => {
  it.each([
    ['1500000000', 9, '1.5'],
    ['212345678', 6, '212.345678'],
    ['1', 9, '0.000000001'],
    ['0', 9, '0'],
    ['1000', 0, '1000'],
    ['18446744073709551615', 0, '18446744073709551615'],
    ['001500', 9, '0.0000015'],
  ])('shows the smallest unit %s with %i decimals as %s', (amount, decimals, expected) => {
    expect(fromSmallestUnit(amount, decimals)).toBe(expected)
  })

  it('is exact with no rounding, also at the smallest step', () => {
    expect(fromSmallestUnit('1234567890123456789', 9)).toBe('1234567890.123456789')
  })

  it('turns a converted text back into the same token units', () => {
    const smallest = toSmallestUnit('1.5', 9)
    expect(smallest).not.toBeNull()
    expect(fromSmallestUnit(smallest ?? '', 9)).toBe('1.5')
  })
})
