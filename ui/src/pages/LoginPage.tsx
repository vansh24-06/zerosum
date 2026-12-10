import { useState, type FormEvent } from 'react'
import { useAuth } from '../auth'
import { ErrorMessage } from '../components'

export function LoginPage() {
  const { login, register, notice } = useAuth()
  const [mode, setMode] = useState<'login' | 'signup'>('login')
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState<unknown>(null)
  const [busy, setBusy] = useState(false)

  async function onSubmit(e: FormEvent) {
    e.preventDefault()
    setBusy(true)
    setError(null)
    try {
      await (mode === 'login' ? login : register)(username, password)
    } catch (err) {
      setError(err)
      setBusy(false)
    }
  }

  const signup = mode === 'signup'
  return (
    <main className="auth">
      <h1 className="brand">Zerosum</h1>
      <form className="card" onSubmit={onSubmit}>
        <div className="tabs" role="tablist">
          {(['login', 'signup'] as const).map((m) => (
            <button
              key={m}
              type="button"
              role="tab"
              aria-selected={mode === m}
              className={mode === m ? 'tab active' : 'tab'}
              onClick={() => {
                setMode(m)
                setError(null)
              }}
            >
              {m === 'login' ? 'Log in' : 'Sign up'}
            </button>
          ))}
        </div>

        {notice && (
          <p className="notice" role="status">
            {notice}
          </p>
        )}

        <label>
          Username
          <input
            value={username}
            onChange={(e) => setUsername(e.target.value)}
            autoComplete="username"
            required
            {...(signup && { pattern: '[A-Za-z0-9_.\\-]{3,50}', title: '3–50 letters, digits, _ . or -' })}
          />
        </label>
        <label>
          Password
          <input
            type="password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            autoComplete={signup ? 'new-password' : 'current-password'}
            required
            minLength={signup ? 8 : undefined}
            maxLength={72}
          />
        </label>
        {signup && <p className="hint">At least 8 characters. Your account starts as a regular user.</p>}

        <ErrorMessage error={error} />
        <button className="primary" disabled={busy}>
          {busy ? 'Please wait…' : signup ? 'Create account' : 'Log in'}
        </button>
      </form>
    </main>
  )
}
