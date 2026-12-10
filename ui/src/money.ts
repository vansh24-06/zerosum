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
