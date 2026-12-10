import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react'
import { ApiError, NetworkError, type AccountSummary, type Page, type RiskRule, type Transfer } from '../api'
import { useAuth, useSession } from '../auth'
import { ErrorMessage } from '../components'
import { formatPaise, parseRupees } from '../money'
import { Link } from '../router'

export function SendPage() {
  const { call } = useAuth()
  const session = useSession()
  const [wallets, setWallets] = useState<AccountSummary[] | null>(null)
  const [error, setError] = useState<unknown>(null)

  const loadWallets = useCallback(() => {
    const query = new URLSearchParams({ ownerUserId: String(session.userId), limit: '200' })
    call<Page<AccountSummary>>(`/accounts?${query}`)
      .then(({ data }) => setWallets(data.items))
      .catch(setError)
  }, [call, session.userId])

  useEffect(loadWallets, [loadWallets])

  const from = Number(new URLSearchParams(window.location.search).get('from')) || undefined
  return (
    <>
      <div className="page-head">
        <h2>Send money</h2>
      </div>
      <ErrorMessage error={error} />
      {wallets && wallets.length === 0 && (
        <p className="card empty">
          You need a wallet to send from. <Link to="/">Open one</Link>.
        </p>
      )}
      {wallets && wallets.length > 0 && <SendMoneyForm wallets={wallets} initialFrom={from} onSent={loadWallets} />}
    </>
  )
}

interface Sent {
  transfer: Transfer
  /** The server recognised the key and returned the original transfer instead of making a new one. */
  replayed: boolean
}

/**
 * The transfer form. Idempotency: one key per attempt. The key is created when an attempt starts and kept
 * for every retry of the SAME form contents, so a double click, a timeout or a lost response can never move
 * money twice: the server returns the first transfer (200, Idempotency-Replayed: true) instead of making
 * another. Success, or editing any field (a different transfer), starts a new attempt with a new key.
 */
export function SendMoneyForm({
  wallets,
  initialFrom,
  onSent,
}: {
  wallets: AccountSummary[]
  initialFrom?: number
  onSent?(): void
}) {
  const { call } = useAuth()
  const [fromId, setFromId] = useState(() =>
    String(wallets.some((w) => w.id === initialFrom) ? initialFrom : wallets[0].id),
  )
  const [toId, setToId] = useState('')
  const [amount, setAmount] = useState('')
  const [description, setDescription] = useState('')
  const [problem, setProblem] = useState<string | null>(null)
  const [error, setError] = useState<unknown>(null)
  const [sent, setSent] = useState<Sent | null>(null)
  const [busy, setBusy] = useState(false)

  // Refs, not state: both must be readable and writable synchronously within one click.
  const attemptKey = useRef<string | null>(null)
  const sending = useRef(false)

  /** Any edit describes a different transfer, so it gets a new key on its next send. */
  function edit(set: (v: string) => void) {
    return (e: { target: { value: string } }) => {
      set(e.target.value)
      attemptKey.current = null
      setError(null)
      setProblem(null)
      setSent(null)
    }
  }

  async function onSubmit(e: FormEvent) {
    e.preventDefault()
    if (sending.current) return // a second click that arrived before React re-rendered the button

    const parsed = parseRupees(amount)
    const to = Number(toId)
    if ('error' in parsed) return setProblem(parsed.error)
    if (!Number.isSafeInteger(to) || to <= 0) return setProblem('Enter the wallet number you are paying.')
    if (to === Number(fromId)) return setProblem('Choose a different wallet to pay than the one you send from.')
    if (!description.trim()) return setProblem('Add a short description, e.g. "dinner".')

    sending.current = true
    attemptKey.current ??= crypto.randomUUID()
    setBusy(true)
    setProblem(null)
    setError(null)
    try {
      const response = await call<Transfer>('/transfers', {
        method: 'POST',
        headers: { 'Idempotency-Key': attemptKey.current },
        body: { fromAccountId: Number(fromId), toAccountId: to, amountPaise: parsed.paise, description: description.trim() },
      })
      setSent({ transfer: response.data, replayed: response.headers.get('Idempotency-Replayed') === 'true' })
      attemptKey.current = null
      setToId('')
      setAmount('')
      setDescription('')
      onSent?.()
    } catch (err) {
      setError(err) // the key is kept: retrying this form resends the same attempt
    } finally {
      sending.current = false
      setBusy(false)
    }
  }

  const uncertain = error instanceof NetworkError || (error instanceof ApiError && error.status >= 500)
  return (
    <form className="card narrow" onSubmit={onSubmit} noValidate>
      <label>
        From
        <select value={fromId} onChange={edit(setFromId)}>
          {wallets.map((w) => (
            <option key={w.id} value={w.id}>
              {w.name} (#{w.id}): {formatPaise(w.balancePaise)}
            </option>
          ))}
        </select>
      </label>
      <label>
        To wallet number
        <input value={toId} onChange={edit(setToId)} inputMode="numeric" placeholder="e.g. 12" />
      </label>
      <label>
        Amount (₹)
        <input value={amount} onChange={edit(setAmount)} inputMode="decimal" placeholder="0.00" />
      </label>
      <label>
        Description
        <input value={description} onChange={edit(setDescription)} maxLength={200} placeholder="dinner" />
      </label>

      {problem && (
        <p className="error" role="alert">
          {problem}
        </p>
      )}
      <TransferError error={error} uncertain={uncertain} />
      {sent && <SentMessage sent={sent} />}

      <button className="primary" disabled={busy}>
        {busy ? 'Sending…' : uncertain ? 'Retry (safe: same attempt)' : 'Send'}
      </button>
    </form>
  )
}

/** A plain-words heading for each risk refusal; the server's detail (with the numbers) follows it. */
export const RISK_HEADINGS: Record<RiskRule, string> = {
  TRANSFERS_PAUSED: 'Transfers are paused.',
  WALLET_FROZEN: 'This wallet is frozen.',
  MAX_AMOUNT: 'Over the limit for one transfer.',
  VELOCITY: 'Too many transfers in a short time.',
  DAILY_LIMIT: 'Daily limit reached.',
  NEW_PAYEE_CAP: 'New payee limit.',
}

function TransferError({ error, uncertain }: { error: unknown; uncertain: boolean }) {
  if (!error) return null
  if (uncertain) {
    return (
      <div className="error" role="alert">
        <strong>We couldn't confirm the transfer.</strong> {(error as Error).message} It may or may not have gone
        through. Retrying is safe: it reuses this attempt's key, so the money can only move once.
      </div>
    )
  }
  if (error instanceof ApiError && error.status === 422 && error.code && error.code in RISK_HEADINGS) {
    return (
      <div className="error risk" role="alert">
        <strong>{RISK_HEADINGS[error.code as RiskRule]}</strong> {error.message}
        <p className="hint">Stopped by a safety check before any money moved. Nothing was taken from your wallet.</p>
      </div>
    )
  }
  if (error instanceof ApiError) {
    const heading =
      error.status === 422 && /insufficient funds/i.test(error.message)
        ? 'Not enough money in this wallet.'
        : error.status === 422
          ? 'Transfer refused.'
          : error.status === 403
            ? 'Not allowed.'
            : error.status === 404
              ? 'Not found.'
              : 'Transfer failed.'
    return (
      <div className="error" role="alert">
        <strong>{heading}</strong> {error.message}
      </div>
    )
  }
  return <ErrorMessage error={error} />
}

function SentMessage({ sent: { transfer, replayed } }: { sent: Sent }) {
  return (
    <p className="success" role="status">
      {replayed ? 'Already sent: this was a retry of an earlier attempt, so nothing moved twice. ' : 'Sent. '}
      {formatPaise(transfer.amountPaise)} to wallet #{transfer.toAccountId}, transfer #{transfer.id} (
      {transfer.status.toLowerCase()}).
    </p>
  )
}
