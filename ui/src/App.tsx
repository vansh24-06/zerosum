import { useEffect, type ReactNode } from 'react'
import { useAuth } from './auth'
import { AdminPage } from './pages/AdminPage'
import { LoginPage } from './pages/LoginPage'
import { SendPage } from './pages/SendPage'
import { WalletPage } from './pages/WalletPage'
import { WalletsPage } from './pages/WalletsPage'
import { Link, matchPath, useRouter } from './router'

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
          <NavLink to="/" active={path === '/' || path.startsWith('/wallets')}>
            Wallets
          </NavLink>
          <NavLink to="/send" active={path === '/send'}>
            Send money
          </NavLink>
          {session.isAdmin && (
            <NavLink to="/admin" active={path === '/admin'}>
              Admin
            </NavLink>
          )}
        </nav>
        <span className="who">
          {session.username}
          {session.isAdmin && <span className="badge">admin</span>}
        </span>
        <button className="link" onClick={() => logout()}>
          Log out
        </button>
      </header>
      <main className="page">{route(path)}</main>
    </>
  )
}

function route(path: string): ReactNode {
  if (path === '/' || path === '/login') return <WalletsPage />
  if (path === '/send') return <SendPage />
  if (path === '/admin') return <AdminPage />
  const wallet = matchPath('/wallets/:id', path)
  if (wallet && /^\d+$/.test(wallet.id)) return <WalletPage id={Number(wallet.id)} />
  return (
    <p className="card empty">
      Page not found. <Link to="/">Back to my wallets</Link>
    </p>
  )
}

function NavLink({ to, active, children }: { to: string; active: boolean; children: ReactNode }) {
  return (
    <Link to={to} aria-current={active ? 'page' : undefined}>
      {children}
    </Link>
  )
}
