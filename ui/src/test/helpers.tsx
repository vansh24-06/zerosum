import { render } from '@testing-library/react'
import type { ReactNode } from 'react'
import { vi, type Mock } from 'vitest'
import { AuthProvider, type Session } from '../auth'
import { RouterProvider } from '../router'

export function testSession(overrides: Partial<Session> = {}): Session {
  return {
    token: 'test-token',
    userId: 42,
    username: 'alice',
    isAdmin: false,
    expiresAt: Date.now() + 15 * 60_000,
    ttlSeconds: 900,
    ...overrides,
  }
}

/** Renders inside the app's providers, already logged in. */
export function renderLoggedIn(ui: ReactNode, session: Session = testSession()) {
  return render(
    <RouterProvider>
      <AuthProvider initialSession={session}>{ui}</AuthProvider>
    </RouterProvider>,
  )
}

export function json(body: unknown, status = 200, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json', ...headers } })
}

/** Replaces the browser's fetch for one test; the returned mock records every call. */
export function mockFetch(): Mock<typeof fetch> {
  const mock = vi.fn<typeof fetch>()
  vi.stubGlobal('fetch', mock)
  return mock
}

/** The calls made to one path ("/api/transfers"), with their parsed headers and body. */
export function callsTo(mock: Mock<typeof fetch>, path: string) {
  return mock.mock.calls
    .filter(([url]) => String(url).split('?')[0] === path)
    .map(([url, init]) => ({
      url: String(url),
      headers: (init?.headers ?? {}) as Record<string, string>,
      body: init?.body ? JSON.parse(String(init.body)) : undefined,
    }))
}
