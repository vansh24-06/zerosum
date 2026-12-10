import { act, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { App } from './App'
import { json, mockFetch, renderLoggedIn, testSession } from './test/helpers'

describe('session expiry', () => {
  afterEach(() => {
    vi.useRealTimers()
  })

  it('returns to the login screen with a clear message when the token expires', async () => {
    vi.useFakeTimers()
    mockFetch().mockResolvedValue(json({ items: [], nextCursor: null }))
    renderLoggedIn(<App />, testSession({ expiresAt: Date.now() + 15 * 60_000, ttlSeconds: 900 }))
    expect(screen.getByText('Log out')).toBeInTheDocument()

    await act(async () => {
      vi.advanceTimersByTime(15 * 60_000)
    })

    expect(screen.getByText('Your session expired (sessions last 15 minutes). Please log in again.')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Log in' })).toBeInTheDocument()
    expect(window.location.pathname).toBe('/login')
  })

  it('also logs out when the API rejects the token with 401', async () => {
    mockFetch().mockResolvedValue(json({ title: 'Unauthorized', status: 401 }, 401))
    renderLoggedIn(<App />)

    expect(await screen.findByText(/Your session expired/)).toBeInTheDocument()
  })
})
