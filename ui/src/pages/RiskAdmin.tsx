import { useCallback, useEffect, useState, type FormEvent } from 'react'
import type { Page, RiskDecision, RiskStatus, SwitchState } from '../api'
import { useAuth } from '../auth'
import { ErrorMessage, formatDateTime } from '../components'
import { formatPaise } from '../money'
import { usePaged } from '../usePaged'
import { RISK_HEADINGS } from './SendPage'

// Kill switches and the record of refused transfers. Every switch change needs a reason; the server stores it
// with the admin's id (taken from the login token, not from anything this page sends).

/**
 * Both risk panels. `version` goes up after every switch change, so the decisions list and the status reload
 * together.
 */
export function RiskAdmin() {
  const [version, setVersion] = useState(0)
  const changed = useCallback(() => setVersion((v) => v + 1), [])
  return (
    <>
      <KillSwitches version={version} onChange={changed} />
      <RiskDecisions version={version} />
    </>
  )
}

function KillSwitches({ version, onChange }: { version: number; onChange(): void }) {
  const { call } = useAuth()
  const [status, setStatus] = useState<RiskStatus | null>(null)
  const [error, setError] = useState<unknown>(null)

  useEffect(() => {
    let current = true
    call<RiskStatus>('/admin/risk/status')
      .then(({ data }) => current && setStatus(data))
      .catch((e) => current && setError(e))
    return () => {
      current = false
    }
  }, [call, version])

  return (
    <section className="card">
      <h3>Kill switches</h3>
      <ErrorMessage error={error} />
      {status && <GlobalSwitch state={status.transfers} onChange={onChange} />}
      <FreezeForm onChange={onChange} />
      {status && status.frozenWallets.length > 0 && (
        <table>
          <thead>
            <tr>
              <th>Frozen wallet</th>
              <th>Since</th>
              <th>By admin</th>
              <th>Reason</th>
            </tr>
          </thead>
          <tbody>
            {status.frozenWallets.map((f) => (
              <tr key={f.id}>
                <td className="num">#{f.accountId}</td>
                <td className="num">{formatDateTime(f.createdAt)}</td>
                <td className="num">#{f.adminUserId}</td>
                <td>{f.reason}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {status && status.frozenWallets.length === 0 && <p className="hint">No wallet is frozen.</p>}
    </section>
  )
}

/** Pauses or resumes every transfer. Shows who flipped it last, when and why. */
function GlobalSwitch({ state, onChange }: { state: SwitchState; onChange(): void }) {
  const { call } = useAuth()
  const [reason, setReason] = useState('')
  const [problem, setProblem] = useState<string | null>(null)
  const [error, setError] = useState<unknown>(null)
  const [busy, setBusy] = useState(false)
  const paused = state.on

  async function onSubmit(e: FormEvent) {
    e.preventDefault()
    if (!reason.trim()) return setProblem('Give a reason: it goes in the audit trail.')
    setBusy(true)
    setProblem(null)
    setError(null)
    try {
      await call<SwitchState>(`/admin/transfers/${paused ? 'resume' : 'pause'}`, {
        method: 'POST',
        body: { reason: reason.trim() },
      })
      setReason('')
      onChange()
    } catch (err) {
      setError(err)
    } finally {
      setBusy(false)
    }
  }

  const last = state.lastChange
  return (
    <form className="switch" onSubmit={onSubmit} noValidate>
      <p className={paused ? 'error' : 'success'} role="status">
        <strong>{paused ? 'All transfers are PAUSED.' : 'Transfers are running.'}</strong>
        {last && (
          <>
            {' '}
            {paused ? 'Paused' : 'Resumed'} {formatDateTime(last.createdAt)} by admin #{last.adminUserId}: “
            {last.reason}”
          </>
        )}
      </p>
      <div className="row">
        <label className="grow">
          Reason
          <input
            value={reason}
            onChange={(e) => setReason(e.target.value)}
            maxLength={200}
            placeholder={paused ? 'incident resolved' : 'suspected fraud wave'}
          />
        </label>
        <button className={paused ? 'primary' : 'danger'} disabled={busy}>
          {paused ? 'Resume transfers' : 'Pause all transfers'}
        </button>
      </div>
      {problem && (
        <p className="error" role="alert">
          {problem}
        </p>
      )}
      <ErrorMessage error={error} />
    </form>
  )
}

/** Freezes or unfreezes one wallet by number. Money may still come IN to a frozen wallet. */
function FreezeForm({ onChange }: { onChange(): void }) {
  const { call } = useAuth()
  const [walletId, setWalletId] = useState('')
  const [reason, setReason] = useState('')
  const [problem, setProblem] = useState<string | null>(null)
  const [error, setError] = useState<unknown>(null)
  const [result, setResult] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  async function submit(action: 'freeze' | 'unfreeze') {
    const id = Number(walletId)
    if (!Number.isSafeInteger(id) || id <= 0) return setProblem('Enter the wallet number.')
    if (!reason.trim()) return setProblem('Give a reason: it goes in the audit trail.')
    setBusy(true)
    setProblem(null)
    setError(null)
    setResult(null)
    try {
      const { data } = await call<SwitchState>(`/admin/wallets/${id}/${action}`, {
        method: 'POST',
        body: { reason: reason.trim() },
      })
      const state = data.on ? 'frozen' : 'not frozen'
      setResult(data.changed ? `Wallet #${id} is now ${state}.` : `Wallet #${id} was already ${state}: nothing changed.`)
      setReason('')
      onChange()
    } catch (err) {
      setError(err)
    } finally {
      setBusy(false)
    }
  }

  return (
    <form className="switch" onSubmit={(e) => e.preventDefault()} noValidate>
      <div className="row">
        <label>
          Wallet number
          <input value={walletId} onChange={(e) => setWalletId(e.target.value)} inputMode="numeric" placeholder="e.g. 12" />
        </label>
        <label className="grow">
          Reason
          <input value={reason} onChange={(e) => setReason(e.target.value)} maxLength={200} placeholder="account takeover reported" />
        </label>
        <button type="button" className="danger" disabled={busy} onClick={() => submit('freeze')}>
          Freeze
        </button>
        <button type="button" disabled={busy} onClick={() => submit('unfreeze')}>
          Unfreeze
        </button>
      </div>
      <p className="hint">A frozen wallet can still receive money; nothing can leave it.</p>
      {problem && (
        <p className="error" role="alert">
          {problem}
        </p>
      )}
      <ErrorMessage error={error} />
      {result && (
        <p className="success" role="status">
          {result}
        </p>
      )}
    </form>
  )
}

function RiskDecisions({ version }: { version: number }) {
  const { call } = useAuth()
  const load = useCallback(
    async (cursor: number | null) => {
      const query = new URLSearchParams({ limit: '20' })
      if (cursor !== null) query.set('cursor', String(cursor))
      return (await call<Page<RiskDecision>>(`/admin/risk-decisions?${query}`)).data
    },
    [call],
  )
  const decisions = usePaged(load, `decisions-${version}`)

  return (
    <section className="card">
      <h3>Recent risk decisions</h3>
      <p className="hint">Transfers refused by a risk check. None of them moved any money.</p>
      <ErrorMessage error={decisions.error} />
      {decisions.loaded && decisions.items.length === 0 && <p className="empty">No transfer has been refused.</p>}
      {decisions.items.length > 0 && (
        <table>
          <thead>
            <tr>
              <th>When</th>
              <th>User</th>
              <th>From → To</th>
              <th>Rule</th>
              <th>Reason</th>
              <th className="amount">Amount</th>
            </tr>
          </thead>
          <tbody>
            {decisions.items.map((d) => (
              <tr key={d.id}>
                <td className="num">{formatDateTime(d.createdAt)}</td>
                <td className="num">{d.userId === null ? 'internal' : `#${d.userId}`}</td>
                <td className="num">
                  #{d.fromAccountId} → #{d.toAccountId}
                </td>
                <td>
                  <span className="status FAILED" title={RISK_HEADINGS[d.rule]}>
                    {d.rule}
                  </span>
                </td>
                <td>{d.reason}</td>
                <td className="amount num">{formatPaise(d.amountPaise)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {decisions.hasMore && (
        <div className="more">
          <button onClick={decisions.loadMore} disabled={decisions.loading}>
            {decisions.loading ? 'Loading…' : 'Load more'}
          </button>
        </div>
      )}
    </section>
  )
}
