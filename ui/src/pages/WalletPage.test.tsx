import { act, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'
import type { StatementEntry } from '../api'
import { callsTo, json, mockFetch, renderLoggedIn } from '../test/helpers'
import { WalletPage } from './WalletPage'

/** Statement lines with ids from..down to (newest first), like the API returns them. */
function entries(from: number, to: number): StatementEntry[] {
  const out: StatementEntry[] = []
  for (let id = from; id >= to; id--) {
    out.push({
      id,
      transactionId: 1000 + id,
      accountId: 7,
      direction: 'CREDIT',
      amountPaise: id * 100,
      createdAt: '2026-12-10T10:00:00Z',
      description: `top-up ${id}`,
    })
  }
  return out
}

/** A fake API for wallet 7 with 25 statement lines: page 1 = ids 25..6, page 2 (cursor 6) = ids 5..1. */
function walletApi() {
  const fetch = mockFetch()
  let releasePage2!: () => void
  const page2Gate = new Promise<void>((resolve) => (releasePage2 = resolve))
  fetch.mockImplementation(async (input) => {
    const url = new URL(String(input), 'http://localhost')
    if (url.pathname === '/api/accounts/7') {
      return json({ id: 7, code: 'w', name: 'Everyday', type: 'LIABILITY', currency: 'INR', ownerUserId: 42, createdAt: '' })
    }
    if (url.pathname === '/api/accounts/7/balance') {
      return json({ accountId: 7, balancePaise: 32_500, display: '₹325.00', currency: 'INR' })
    }
    if (url.pathname === '/api/accounts/7/entries') {
      if (url.searchParams.get('cursor') === null) return json({ entries: entries(25, 6), nextCursor: 6 })
      if (url.searchParams.get('cursor') === '6') {
        await page2Gate
        return json({ entries: entries(5, 1), nextCursor: null })
      }
    }
    return json({ detail: 'unexpected ' + url }, 500)
  })
  return { fetch, releasePage2 }
}

const rows = () => within(screen.getAllByRole('table')[0]).getAllByRole('row').slice(1) // minus the header

describe('WalletPage statement pagination', () => {
  it('loads the first page, then appends the next page with nextCursor until there is none', async () => {
    const { fetch, releasePage2 } = walletApi()
    renderLoggedIn(<WalletPage id={7} />)

    expect(await screen.findByText('₹325.00')).toBeInTheDocument()
    await waitFor(() => expect(rows()).toHaveLength(20))
    expect(rows()[0]).toHaveTextContent('top-up 25')
    expect(callsTo(fetch, '/api/accounts/7/entries')[0].url).toBe('/api/accounts/7/entries?limit=20')

    releasePage2()
    await userEvent.setup().click(screen.getByRole('button', { name: 'Load more' }))

    await waitFor(() => expect(rows()).toHaveLength(25))
    expect(callsTo(fetch, '/api/accounts/7/entries')[1].url).toBe('/api/accounts/7/entries?limit=20&cursor=6')
    const descriptions = rows().map((r) => within(r).getAllByRole('cell')[1].textContent)
    expect(descriptions).toEqual(entries(25, 1).map((e) => e.description)) // each once, newest first
    expect(screen.queryByRole('button', { name: 'Load more' })).not.toBeInTheDocument()
  })

  it('fetches the next page once even if "Load more" is clicked twice quickly', async () => {
    const { fetch, releasePage2 } = walletApi()
    renderLoggedIn(<WalletPage id={7} />)
    await waitFor(() => expect(rows()).toHaveLength(20))

    // Both clicks before React re-renders the button as disabled (see the double-click test of the transfer form).
    const more = screen.getByRole('button', { name: 'Load more' })
    act(() => {
      more.click()
      more.click()
    })
    releasePage2()

    await waitFor(() => expect(rows()).toHaveLength(25))
    expect(callsTo(fetch, '/api/accounts/7/entries')).toHaveLength(2)
  })
})
