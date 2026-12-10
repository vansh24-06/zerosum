import { useCallback, useState, type FormEvent } from 'react'
import type { AccountSummary, Page } from '../api'
import { useAuth, useSession } from '../auth'
import { ErrorMessage } from '../components'
import { formatPaise } from '../money'
import { Link } from '../router'
import { usePaged } from '../usePaged'

export function WalletsPage() {
  const { call } = useAuth()
  const session = useSession()

  // Always ask for our own accounts by id: for an admin, GET /accounts without it would list everyone's.
  const load = useCallback(
    async (cursor: number | null) => {
      const query = new URLSearchParams({ ownerUserId: String(session.userId), limit: '50' })
      if (cursor !== null) query.set('cursor', String(cursor))
      return (await call<Page<AccountSummary>>(`/accounts?${query}`)).data
    },
    [call, session.userId],
  )
  const wallets = usePaged(load, String(session.userId))

  return (
    <>
      <div className="page-head">
        <h2>My wallets</h2>
      </div>

      <ErrorMessage error={wallets.error} />
      {wallets.loaded && wallets.items.length === 0 && (
        <p className="card empty">You have no wallets yet. Open one below to start.</p>
      )}
      <ul className="wallets">
        {wallets.items.map((w) => (
          <li key={w.id}>
            <Link to={`/wallets/${w.id}`} className="card wallet">
              <div className="name">{w.name}</div>
              <div className="meta">Wallet #{w.id}</div>
              <div className="balance num">{formatPaise(w.balancePaise)}</div>
            </Link>
          </li>
        ))}
      </ul>
      {wallets.hasMore && (
        <div className="more">
          <button onClick={wallets.loadMore} disabled={wallets.loading}>
            {wallets.loading ? 'Loading…' : 'Load more'}
          </button>
        </div>
      )}

      <OpenWallet onOpened={wallets.reload} />
    </>
  )
}

function OpenWallet({ onOpened }: { onOpened(): void }) {
  const { call } = useAuth()
  const session = useSession()
  const [name, setName] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<unknown>(null)

  async function onSubmit(e: FormEvent) {
    e.preventDefault()
    setBusy(true)
    setError(null)
    try {
      // The code only has to be unique; users never see it. A wallet is a LIABILITY account: money the
      // bank owes you. New wallets start at ₹0.00 and are topped up by an admin.
      const code = `wallet:${session.username}:${crypto.randomUUID().slice(0, 8)}`
      await call('/accounts', { method: 'POST', body: { code, name: name.trim(), type: 'LIABILITY' } })
      setName('')
      onOpened()
    } catch (err) {
      setError(err)
    } finally {
      setBusy(false)
    }
  }

  return (
    <form className="card narrow" onSubmit={onSubmit} style={{ marginTop: '1.5rem' }}>
      <h3>Open a wallet</h3>
      <label>
        Name
        <input value={name} onChange={(e) => setName(e.target.value)} maxLength={200} placeholder="Everyday" required />
      </label>
      <ErrorMessage error={error} />
      <button className="primary" disabled={busy || !name.trim()}>
        {busy ? 'Opening…' : 'Open wallet'}
      </button>
    </form>
  )
}
