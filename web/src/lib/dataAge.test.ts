import { describe, expect, it } from 'vitest'
import { dataAgeSeconds } from './dataAge'

// Unit tests of the data age text (architecture.md 9.3).

describe('dataAgeSeconds (architecture.md 9.3)', () => {
  it.each([
    [2300, '2.3'],
    [0, '0.0'],
    [100, '0.1'],
    [1000, '1.0'],
    [12345, '12.3'],
  ])('shows %i ms as %s s', (dataAgeMs, expected) => {
    expect(dataAgeSeconds(dataAgeMs)).toBe(expected)
  })

  it.each([
    [49, '0.0'],
    [50, '0.1'],
    [149, '0.1'],
    [150, '0.2'],
    [249, '0.2'],
    [250, '0.3'],
    [349, '0.3'],
    [350, '0.4'],
    [949, '0.9'],
    [950, '1.0'],
    [1050, '1.1'],
    [1150, '1.2'],
    [1250, '1.3'],
  ])('rounds %i ms half up to %s s, also at ties', (dataAgeMs, expected) => {
    expect(dataAgeSeconds(dataAgeMs)).toBe(expected)
  })
})
