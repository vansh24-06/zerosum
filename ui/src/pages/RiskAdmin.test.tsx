import { screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'
import type { RiskDecision, RiskStatus, SwitchEvent } from '../api'
import { callsTo, json, mockFetch, renderLoggedIn, testSession } from '../test/helpers'
import { RiskAdmin } from './RiskAdmin'

const admin = testSession({ isAdmin: true, userId: 1, username: 'admin' })

const freezeEvent: SwitchEvent = {
  id: 3,
  accountId: 12,
  on: true,
  adminUserId: 1,
  reason: 'account takeover reported',
  createdAt: '2026-12-10T10:00:00Z',
}

const decision: RiskDecision = {
  id: 40,
  userId: 42,
  fromAccountId: 5,
  toAccountId: 9,
  amountPaise: 600_000,
  idempotencyKey: 'k',
  rule: 'NEW_PAYEE_CAP',
  reason: 'New payee: at most ₹5000.00 in all for the first 24 h; ₹0.00 sent so far',
  createdAt: '2026-12-10T10:05:00Z',
}

/** A fake server: answers by method and path, and remembers whether transfers are paused. */
function fakeServer(initial: { paused?: boolean; frozen?: SwitchEvent[]; decisions?: RiskDecision[] } = {}) {
  let paused = initial.paused ?? false
  let lastChange: SwitchEvent | null = null
  const fetch = mockFetch()
  fetch.mockImplementation(async (url, init) => {
    const path = String(url).split('?')[0]
    const method = init?.method ?? 'GET'
    const body = init?.body ? JSON.parse(String(init.body)) : undefined
    if (method === 'GET' && path === '/api/admin/risk/status') {
      const status: RiskStatus = {
        transfers: { accountId: null, on: paused, changed: false, lastChange },
        frozenWallets: initial.frozen ?? [],
      }
      return json(status)
    }
    if (method === 'GET' && path === '/api/admin/risk-decisions') {
      return json({ items: initial.decisions ?? [], nextCursor: null })
    }
    if (method === 'POST' && (path === '/api/admin/transfers/pause' || path === '/api/admin/transfers/resume')) {
      paused = path.endsWith('pause')
      lastChange = { id: 9, accountId: null, on: paused, adminUserId: 1, reason: body.reason, createdAt: '2026-12-10T11:00:00Z' }
      return json({ accountId: null, on: paused, changed: true, lastChange })
    }
    const freeze = /^\/api\/admin\/wallets\/(\d+)\/(freeze|unfreeze)$/.exec(path)
    if (method === 'POST' && freeze) {
      const on = freeze[2] === 'freeze'
      return json({ accountId: Number(freeze[1]), on, changed: freeze[1] !== '7', lastChange: null })
    }
    return json({ title: 'Not Found', status: 404 }, 404)
  })
  return fetch
}

describe('RiskAdmin', () => {
  it('pauses all transfers with a reason, then shows them paused with who and why', async () => {
    const fetch = fakeServer()
    renderLoggedIn(<RiskAdmin />, admin)
    const user = userEvent.setup()

    expect(await screen.findByText('Transfers are running.')).toBeInTheDocument()
    const reason = screen.getAllByLabelText('Reason')[0]
    await user.type(reason, 'suspected fraud wave')
    await user.click(screen.getByRole('button', { name: 'Pause all transfers' }))

    expect(await screen.findByText('All transfers are PAUSED.')).toBeInTheDocument()
    expect(screen.getByText(/by admin #1: “suspected fraud wave”/)).toBeInTheDocument()
    expect(callsTo(fetch, '/api/admin/transfers/pause')[0].body).toEqual({ reason: 'suspected fraud wave' })
    expect(screen.getByRole('button', { name: 'Resume transfers' })).toBeInTheDocument()
  })

  it('will not flip a switch without a reason', async () => {
    const fetch = fakeServer()
    renderLoggedIn(<RiskAdmin />, admin)
    const user = userEvent.setup()

    await user.click(await screen.findByRole('button', { name: 'Pause all transfers' }))

    expect(screen.getByRole('alert')).toHaveTextContent('Give a reason: it goes in the audit trail.')
    expect(callsTo(fetch, '/api/admin/transfers/pause')).toHaveLength(0)
  })

  it('freezes a wallet by number with a reason, and says when nothing changed', async () => {
    const fetch = fakeServer()
    renderLoggedIn(<RiskAdmin />, admin)
    const user = userEvent.setup()

    await screen.findByText('Transfers are running.')
    await user.type(screen.getByLabelText('Wallet number'), '12')
    await user.type(screen.getAllByLabelText('Reason')[1], 'account takeover reported')
    await user.click(screen.getByRole('button', { name: 'Freeze' }))

    expect(await screen.findByText('Wallet #12 is now frozen.')).toBeInTheDocument()
    expect(callsTo(fetch, '/api/admin/wallets/12/freeze')[0].body).toEqual({ reason: 'account takeover reported' })

    await user.clear(screen.getByLabelText('Wallet number'))
    await user.type(screen.getByLabelText('Wallet number'), '7')
    await user.type(screen.getAllByLabelText('Reason')[1], 'again')
    await user.click(screen.getByRole('button', { name: 'Unfreeze' }))
    expect(await screen.findByText('Wallet #7 was already not frozen: nothing changed.')).toBeInTheDocument()
  })

  it('lists frozen wallets and recent risk decisions', async () => {
    fakeServer({ frozen: [freezeEvent], decisions: [decision, { ...decision, id: 39, userId: null, rule: 'DAILY_LIMIT' }] })
    renderLoggedIn(<RiskAdmin />, admin)

    const frozenRow = (await screen.findByText('account takeover reported')).closest('tr')!
    expect(within(frozenRow).getByText('#12')).toBeInTheDocument()

    const rows = (await screen.findAllByText('#5 → #9')).map((cell) => cell.closest('tr')!)
    expect(rows).toHaveLength(2)
    expect(within(rows[0]).getByText('NEW_PAYEE_CAP')).toBeInTheDocument()
    expect(within(rows[0]).getByText('#42')).toBeInTheDocument()
    expect(within(rows[0]).getByText('₹6,000.00')).toBeInTheDocument()
    expect(within(rows[1]).getByText('internal')).toBeInTheDocument()
  })
})
