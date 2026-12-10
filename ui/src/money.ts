// Money is integer paise everywhere in the API and in this app's state. Rupees exist only as text on
// screen. JavaScript numbers are exact for integers up to 2^53 (about ₹90 lakh crore), far above any
// balance here; we check that rather than silently rounding.

const groupIndian = new Intl.NumberFormat('en-IN', { maximumFractionDigits: 0 })

/** 1234567 -> "₹12,345.67", -5 -> "-₹0.05". Same digits as the server's Paise.format, with Indian grouping. */
export function formatPaise(paise: number): string {
  if (!Number.isSafeInteger(paise)) throw new RangeError(`Not a whole number of paise: ${paise}`)
  const sign = paise < 0 ? '-' : ''
  const abs = Math.abs(paise)
  const rest = abs % 100
  const rupees = (abs - rest) / 100 // exact: abs - rest is a multiple of 100
  return `${sign}₹${groupIndian.format(rupees)}.${String(rest).padStart(2, '0')}`
}

/** The most rupees we accept in a form; keeps paise far below 2^53, where numbers stop being exact. */
const MAX_RUPEE_DIGITS = 12

/**
 * Parses what a person typed ("1,234.5", "250", "0.75") into integer paise, using only string and integer
 * arithmetic. parseFloat would be wrong: 0.29 * 100 = 28.999999999999996 in floating point.
 */
export function parseRupees(input: string): { paise: number } | { error: string } {
  const text = input.trim().replace(/^₹\s*/, '').replace(/,/g, '')
  const match = /^(\d+)(?:\.(\d{0,2}))?$/.exec(text)
  if (!match) {
    return { error: /\.\d{3,}$/.test(text) ? 'Use at most 2 digits after the point (paise).' : 'Enter an amount like 250 or 99.50.' }
  }
  const [, rupees, fraction = ''] = match
  if (rupees.replace(/^0+/, '').length > MAX_RUPEE_DIGITS) return { error: 'That amount is too large.' }
  const paise = Number(rupees) * 100 + Number(fraction.padEnd(2, '0'))
  if (paise <= 0) return { error: 'Enter an amount greater than zero.' }
  return { paise }
}
