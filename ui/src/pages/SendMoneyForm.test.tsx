import { act, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'
import type { AccountSummary } from '../api'
import { callsTo, json, mockFetch, renderLoggedIn } from '../test/helpers'
import { SendMoneyForm } from './SendPage'

const wallet: AccountSummary = {
  id: 5,
  code: 'wallet:alice',
  name: 'Everyday',
  type: 'LIABILITY',
  currency: 'INR',
  ownerUserId: 42,
  createdAt: '2026-12-10T10:00:00Z',
  balancePaise: 10_000,
}

const transfer = {
  id: 77,
  idempotencyKey: 'k',
  fromAccountId: 5,
  toAccountId: 9,
  amountPaise: 12_350,
  description: 'dinner',
  hold: false,
  status: 'COMPLETED',
  ledgerTransactionId: 300,
  createdAt: '2026-12-10T10:01:00Z',
  holdExpiresAt: null,
}

async function fillForm(to = '9', amount = '123.50', description = 'dinner') {
  const user = userEvent.setup()
  await user.type(screen.getByLabelText('To wallet number'), to)
  await user.type(screen.getByLabelText('Amount (₹)'), amount)
  await user.type(screen.getByLabelText('Description'), description)
  return user
}

const keyOf = (call: { headers: Record<string, string> }) => call.headers['Idempotency-Key']

describe('SendMoneyForm', () => {
  it('reuses the same Idempotency-Key when retrying after a network failure, and the server replays', async () => {
    const fetch = mockFetch()
    fetch
      .mockRejectedValueOnce(new TypeError('Failed to fetch')) // the response was lost
      .mockResolvedValueOnce(json(transfer, 200, { 'Idempotency-Replayed': 'true' }))
    renderLoggedIn(<SendMoneyForm wallets={[wallet]} />)
    const user = await fillForm()

    await user.click(screen.getByRole('button', { name: 'Send' }))
    expect(await screen.findByText("We couldn't confirm the transfer.")).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: 'Retry (safe: same attempt)' }))
    expect(await screen.findByText(/Already sent: this was a retry/)).toBeInTheDocument()

    const posts = callsTo(fetch, '/api/transfers')
    expect(posts).toHaveLength(2)
    expect(keyOf(posts[0])).toMatch(/^[0-9a-f-]{36}$/)
    expect(keyOf(posts[1])).toBe(keyOf(posts[0]))
    expect(posts[1].body).toEqual(posts[0].body)
    expect(posts[0].body).toEqual({ fromAccountId: 5, toAccountId: 9, amountPaise: 12_350, description: 'dinner' })
  })

  it('sends one request for a double click', async () => {
    const fetch = mockFetch()
    let answer!: (r: Response) => void
    fetch.mockReturnValueOnce(new Promise<Response>((resolve) => (answer = resolve)))
    renderLoggedIn(<SendMoneyForm wallets={[wallet]} />)
    await fillForm()

    // Two clicks in the same tick, before React can re-render the button as disabled. The DOM's own click()
    // (not Testing Library's fireEvent, which re-renders between events) submits the form synchronously,
    // like the browser does for two quick clicks queued in one task.
    const send = screen.getByRole('button', { name: 'Send' })
    act(() => {
      send.click()
      send.click()
    })
    answer(json(transfer, 201, { 'Idempotency-Replayed': 'false' }))

    expect(await screen.findByText(/^Sent\./)).toBeInTheDocument()
    expect(callsTo(fetch, '/api/transfers')).toHaveLength(1)
  })

  it('starts a new attempt with a new key after an edit, and after a success', async () => {
    const fetch = mockFetch()
    fetch
      .mockRejectedValueOnce(new TypeError('Failed to fetch'))
      .mockResolvedValueOnce(json(transfer, 201))
      .mockResolvedValueOnce(json({ ...transfer, id: 78 }, 201))
    renderLoggedIn(<SendMoneyForm wallets={[wallet]} />)
    const user = await fillForm()

    await user.click(screen.getByRole('button', { name: 'Send' }))
    await screen.findByText("We couldn't confirm the transfer.")
    await user.clear(screen.getByLabelText('Amount (₹)')) // editing makes it a different transfer
    await user.type(screen.getByLabelText('Amount (₹)'), '99')
    await user.click(screen.getByRole('button', { name: 'Send' }))
    await screen.findByText(/^Sent\./)

    await fillForm('9', '1', 'again')
    await user.click(screen.getByRole('button', { name: 'Send' }))
    await screen.findByText(/transfer #78/)

    const keys = callsTo(fetch, '/api/transfers').map(keyOf)
    expect(new Set(keys).size).toBe(3)
  })

  it('shows an overdraft clearly and does not offer it as a retry', async () => {
    const fetch = mockFetch()
    fetch.mockResolvedValueOnce(
      json({ title: 'Unprocessable Content', status: 422, detail: 'Insufficient funds in account 5' }, 422),
    )
    renderLoggedIn(<SendMoneyForm wallets={[wallet]} />)
    const user = await fillForm('9', '500')

    await user.click(screen.getByRole('button', { name: 'Send' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Not enough money in this wallet. Insufficient funds in account 5')
    expect(screen.getByRole('button', { name: 'Send' })).toBeEnabled()
    expect(screen.queryByText(/Retry/)).not.toBeInTheDocument()
  })

  it('shows a risk refusal with a plain heading, the server\'s numbers, and that no money moved', async () => {
    const fetch = mockFetch()
    fetch.mockResolvedValueOnce(
      json(
        {
          title: 'Refused by risk check',
          status: 422,
          code: 'DAILY_LIMIT',
          detail: '₹1900.00 out of this wallet today already; ₹123.50 more would pass the daily limit of ₹2000.00',
        },
        422,
      ),
    )
    renderLoggedIn(<SendMoneyForm wallets={[wallet]} />)
    const user = await fillForm()

    await user.click(screen.getByRole('button', { name: 'Send' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Daily limit reached.')
    expect(alert).toHaveTextContent('₹123.50 more would pass the daily limit of ₹2000.00')
    expect(alert).toHaveTextContent('Stopped by a safety check before any money moved.')
    expect(screen.getByRole('button', { name: 'Send' })).toBeEnabled() // a definite "no": not a retry
  })

  it.each([
    ['WALLET_FROZEN', 'This wallet is frozen.'],
    ['TRANSFERS_PAUSED', 'Transfers are paused.'],
    ['NEW_PAYEE_CAP', 'New payee limit.'],
    ['VELOCITY', 'Too many transfers in a short time.'],
    ['MAX_AMOUNT', 'Over the limit for one transfer.'],
  ])('names the %s refusal', async (code, heading) => {
    mockFetch().mockResolvedValueOnce(json({ title: 'Refused by risk check', status: 422, code, detail: 'details' }, 422))
    renderLoggedIn(<SendMoneyForm wallets={[wallet]} />)
    const user = await fillForm()

    await user.click(screen.getByRole('button', { name: 'Send' }))

    expect(await screen.findByRole('alert')).toHaveTextContent(`${heading} details`)
  })

  it('checks the amount before sending anything', async () => {
    const fetch = mockFetch()
    renderLoggedIn(<SendMoneyForm wallets={[wallet]} />)
    const user = await fillForm('9', '10.999')

    await user.click(screen.getByRole('button', { name: 'Send' }))

    expect(screen.getByRole('alert')).toHaveTextContent('Use at most 2 digits after the point (paise).')
    expect(fetch).not.toHaveBeenCalled()
  })
})
