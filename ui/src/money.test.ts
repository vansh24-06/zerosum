import { describe, expect, it } from 'vitest'
import { formatPaise, parseRupees } from './money'

describe('formatPaise', () => {
  it('formats integer paise as rupees with Indian digit grouping', () => {
    expect(formatPaise(0)).toBe('₹0.00')
    expect(formatPaise(5)).toBe('₹0.05')
    expect(formatPaise(12_345)).toBe('₹123.45')
    expect(formatPaise(12_345_678_90)).toBe('₹1,23,45,678.90')
    expect(formatPaise(-5)).toBe('-₹0.05')
  })

  it('refuses anything that is not a whole number of paise', () => {
    expect(() => formatPaise(1.5)).toThrow(RangeError)
  })
})

describe('parseRupees', () => {
  it('turns typed rupees into integer paise without floating-point error', () => {
    expect(parseRupees('0.29')).toEqual({ paise: 29 }) // 0.29 * 100 is 28.999999999999996 in floating point
    expect(parseRupees('1,234.5')).toEqual({ paise: 123_450 })
    expect(parseRupees(' ₹250 ')).toEqual({ paise: 25_000 })
    expect(parseRupees('99.')).toEqual({ paise: 9_900 })
  })

  it('rejects amounts that are not positive rupees with at most 2 decimals', () => {
    for (const bad of ['', 'abc', '-5', '1e3', '0', '0.00', '10.999', '9999999999999']) {
      expect(parseRupees(bad)).toHaveProperty('error')
    }
  })
})
