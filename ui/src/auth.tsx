import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react'
import { ApiError, apiRequest, type RequestOptions, type Token } from './api'

// The session lives only in React state (memory), never in localStorage or a cookie: a script injected
// into the page can't read it from storage, and closing or reloading the tab logs you out. The price is
// having to log in again after a reload.

export interface Session {
  token: string
  userId: number
  username: string
  isAdmin: boolean
  /** Epoch ms when the token stops working. */
  expiresAt: number
  ttlSeconds: number
}

interface AuthContextValue {
  session: Session | null
  /** Shown on the login screen, e.g. why you were logged out. */
  notice: string | null
  login(username: string, password: string): Promise<void>
  register(username: string, password: string): Promise<void>
  logout(notice?: string): void
  /** apiRequest with the session's token; a 401 ends the session with the "expired" notice. */
  call<T>(path: string, options?: Omit<RequestOptions, 'token'>): Promise<{ data: T; status: number; headers: Headers }>
}

const AuthContext = createContext<AuthContextValue | null>(null)

export function sessionExpiredNotice(ttlSeconds: number): string {
  const minutes = Math.round(ttlSeconds / 60)
  return `Your session expired (sessions last ${minutes} minutes). Please log in again.`
}

/**
 * Reads the claims of a JWT. Only for display and to show or hide admin screens: the server checks the
 * signature and the role on every request, so editing these in the browser grants nothing.
 */
export function readClaims(jwt: string): { sub: string; username: string; roles: string[] } {
  const payload = jwt.split('.')[1] ?? ''
  const base64 = payload.replace(/-/g, '+').replace(/_/g, '/').padEnd(Math.ceil(payload.length / 4) * 4, '=')
  const bytes = Uint8Array.from(atob(base64), (c) => c.charCodeAt(0))
  return JSON.parse(new TextDecoder().decode(bytes))
}

export function sessionFromToken(token: Token, now = Date.now()): Session {
  const claims = readClaims(token.accessToken)
  return {
    token: token.accessToken,
    userId: Number(claims.sub),
    username: claims.username,
    isAdmin: (claims.roles ?? []).includes('ADMIN'),
    // From expiresIn rather than the token's exp claim, so a wrong clock on this computer doesn't matter.
    expiresAt: now + token.expiresIn * 1000,
    ttlSeconds: token.expiresIn,
  }
}

/** `initialSession` lets tests start logged in; the app always starts logged out. */
export function AuthProvider({ children, initialSession = null }: { children: ReactNode; initialSession?: Session | null }) {
  const [session, setSession] = useState<Session | null>(initialSession)
  const [notice, setNotice] = useState<string | null>(null)

  const logout = useCallback((why?: string) => {
    setSession(null)
    setNotice(why ?? null)
  }, [])

  const login = useCallback(async (username: string, password: string) => {
    const { data } = await apiRequest<Token>('/auth/login', { method: 'POST', body: { username, password } })
    setSession(sessionFromToken(data))
    setNotice(null)
  }, [])

  const register = useCallback(
    async (username: string, password: string) => {
      await apiRequest('/auth/register', { method: 'POST', body: { username, password } })
      await login(username, password)
    },
    [login],
  )

  // Log out the moment the token expires, even if the user does nothing, rather than letting the next
  // click fail. A timer is set per session; logging out (or a new login) clears it.
  useEffect(() => {
    if (!session) return
    const timer = setTimeout(() => logout(sessionExpiredNotice(session.ttlSeconds)), session.expiresAt - Date.now())
    return () => clearTimeout(timer)
  }, [session, logout])

  const call = useCallback(
    async <T,>(path: string, options: Omit<RequestOptions, 'token'> = {}) => {
      try {
        return await apiRequest<T>(path, { ...options, token: session?.token })
      } catch (e) {
        // A 401 with a token means the server no longer accepts it: expired, or the server's key changed.
        if (e instanceof ApiError && e.status === 401 && session) {
          logout(sessionExpiredNotice(session.ttlSeconds))
        }
        throw e
      }
    },
    [session, logout],
  )

  const value = useMemo(
    () => ({ session, notice, login, register, logout, call }),
    [session, notice, login, register, logout, call],
  )
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>
}

export function useAuth(): AuthContextValue {
  const value = useContext(AuthContext)
  if (!value) throw new Error('useAuth must be used inside <AuthProvider>')
  return value
}

/** For pages that only render when logged in. */
export function useSession(): Session {
  const { session } = useAuth()
  if (!session) throw new Error('No session')
  return session
}
