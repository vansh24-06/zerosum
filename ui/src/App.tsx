import { useEffect } from 'react'
import { useAuth } from './auth'
import { LoginPage } from './pages/LoginPage'
import { Link, useRouter } from './router'

export function App() {
  const { session, logout } = useAuth()
  const { path, navigate } = useRouter()

  // Logged out (including by expiry): show the login screen at /login. Logged in: leave /login.
  useEffect(() => {
    if (!session && path !== '/login') navigate('/login')
    if (session && path === '/login') navigate('/')
  }, [session, path, navigate])

  if (!session) return <LoginPage />

  return (
    <>
      <header className="topbar">
        <Link to="/" className="brand">
          Zerosum
        </Link>
        <nav>
          <Link to="/">Wallets</Link>
        </nav>
        <span className="who">
          {session.username}
          {session.isAdmin && <span className="badge">admin</span>}
        </span>
        <button className="link" onClick={() => logout()}>
          Log out
        </button>
      </header>
      <main className="page">
        <h2>Welcome, {session.username}</h2>
        <p>You are logged in.</p>
      </main>
    </>
  )
}
