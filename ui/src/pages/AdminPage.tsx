import { useCallback, useEffect, useState } from 'react'
import type { Page, ReconciliationReport, ReconciliationSummary, Transfer, TransferEvent, TransferStatus } from '../api'
import { useAuth, useSession } from '../auth'
import { ErrorMessage, formatDateTime } from '../components'
import { formatPaise } from '../money'
import { usePaged } from '../usePaged'
import { RiskAdmin } from './RiskAdmin'

// Showing this page is a convenience: the server refuses admin data and actions to non-admins (403) whatever
// the browser does. The only actions here are the kill switches (see RiskAdmin).

const STATUSES: TransferStatus[] = ['PENDING', 'COMPLETED', 'FAILED', 'REVERSED']

export function AdminPage() {
  const session = useSession()
  if (!session.isAdmin) return <p className="card empty">This page is for admins.</p>
  return (
    <>
      <div className="page-head">
        <h2>Admin</h2>
      </div>
      <RiskAdmin />
      <LatestReconciliation />
      <RecentTransfers />
      <Reversals />
    </>
  )
}

function RecentTransfers() {
  const { call } = useAuth()
  const [status, setStatus] = useState<TransferStatus | ''>('')
  const load = useCallback(
    async (cursor: number | null) => {
      const query = new URLSearchParams({ limit: '20' })
      if (status) query.set('status', status)
      if (cursor !== null) query.set('cursor', String(cursor))
      return (await call<Page<Transfer>>(`/transfers?${query}`)).data
    },
    [call, status],
  )
  const transfers = usePaged(load, status)

  return (
    <section className="card">
      <div className="page-head">
        <h3>Recent transfers</h3>
        <label style={{ flexDirection: 'row', alignItems: 'center', gap: '0.5rem' }}>
          Status
          <select value={status} onChange={(e) => setStatus(e.target.value as TransferStatus | '')}>
            <option value="">All</option>
            {STATUSES.map((s) => (
              <option key={s}>{s}</option>
            ))}
          </select>
        </label>
      </div>
      <ErrorMessage error={transfers.error} />
      {transfers.loaded && transfers.items.length === 0 && <p className="empty">No transfers.</p>}
      {transfers.items.length > 0 && (
        <table>
          <thead>
            <tr>
              <th>#</th>
              <th>Created</th>
              <th>From → To</th>
              <th>Description</th>
              <th>Status</th>
              <th className="amount">Amount</th>
            </tr>
          </thead>
          <tbody>
            {transfers.items.map((t) => (
              <tr key={t.id}>
                <td className="num">{t.id}</td>
                <td className="num">{formatDateTime(t.createdAt)}</td>
                <td className="num">
                  #{t.fromAccountId} → #{t.toAccountId}
                </td>
                <td>{t.description}</td>
                <td>
                  <span className={`status ${t.status}`}>{t.status}</span>
                  {t.hold && <span className="hint"> hold</span>}
                </td>
                <td className="amount num">{formatPaise(t.amountPaise)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {transfers.hasMore && (
        <div className="more">
          <button onClick={transfers.loadMore} disabled={transfers.loading}>
            {transfers.loading ? 'Loading…' : 'Load more'}
          </button>
        </div>
      )}
    </section>
  )
}

interface Reversal {
  transfer: Transfer
  event: TransferEvent | undefined
}

function Reversals() {
  const { call } = useAuth()
  // A reversal is a transfer whose latest event is REVERSED; that event carries the reason and the time.
  const load = useCallback(
    async (cursor: number | null) => {
      const query = new URLSearchParams({ status: 'REVERSED', limit: '10' })
      if (cursor !== null) query.set('cursor', String(cursor))
      const page = (await call<Page<Transfer>>(`/transfers?${query}`)).data
      const items: Reversal[] = await Promise.all(
        page.items.map(async (transfer) => {
          const events = (await call<TransferEvent[]>(`/transfers/${transfer.id}/events`)).data
          return { transfer, event: events.findLast((e) => e.toStatus === 'REVERSED') }
        }),
      )
      return { items, nextCursor: page.nextCursor }
    },
    [call],
  )
  const reversals = usePaged(load, 'reversals')

  return (
    <section className="card">
      <h3>Reversals</h3>
      <ErrorMessage error={reversals.error} />
      {reversals.loaded && reversals.items.length === 0 && <p className="empty">No reversals.</p>}
      {reversals.items.length > 0 && (
        <table>
          <thead>
            <tr>
              <th>Transfer</th>
              <th>Reversed</th>
              <th>Reason</th>
              <th>From → To</th>
              <th className="amount">Amount</th>
            </tr>
          </thead>
          <tbody>
            {reversals.items.map(({ transfer: t, event }) => (
              <tr key={t.id}>
                <td className="num">#{t.id}</td>
                <td className="num">{event ? formatDateTime(event.createdAt) : '—'}</td>
                <td>{event?.reason ?? '—'}</td>
                <td className="num">
                  #{t.fromAccountId} → #{t.toAccountId}
                </td>
                <td className="amount num">{formatPaise(t.amountPaise)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {reversals.hasMore && (
        <div className="more">
          <button onClick={reversals.loadMore} disabled={reversals.loading}>
            {reversals.loading ? 'Loading…' : 'Load more'}
          </button>
        </div>
      )}
    </section>
  )
}

const EXCEPTION_LABELS: Record<ReconciliationReport['exceptions'][number]['type'], string> = {
  MISSING_IN_FILE: 'Missing in bank file',
  MISSING_IN_LEDGER: 'Missing in ledger',
  AMOUNT_MISMATCH: 'Amount mismatch',
  DUPLICATE_IN_FILE: 'Duplicate in bank file',
}

function LatestReconciliation() {
  const { call } = useAuth()
  const [report, setReport] = useState<ReconciliationReport | null | undefined>(undefined)
  const [error, setError] = useState<unknown>(null)

  useEffect(() => {
    let current = true
    // The list is newest first, so its first item is the latest reconciled day; then fetch that day's details.
    call<Page<ReconciliationSummary, string>>('/reconciliations?limit=1')
      .then(async ({ data }) => {
        const latest = data.items[0]
        const full = latest ? (await call<ReconciliationReport>(`/reconciliations/${latest.businessDate}`)).data : null
        if (current) setReport(full)
      })
      .catch((e) => current && setError(e))
    return () => {
      current = false
    }
  }, [call])

  return (
    <section className="card">
      <h3>Latest reconciliation</h3>
      <ErrorMessage error={error} />
      {report === null && <p className="empty">No day has been reconciled yet.</p>}
      {report && (
        <>
          <p className="hint">
            Business day <strong>{report.businessDate}</strong>, file {report.fileName}, last run{' '}
            {formatDateTime(report.lastRunAt)} (run {report.runCount} time{report.runCount === 1 ? '' : 's'}).
          </p>
          <dl className="stats">
            <div>
              <dt>Ledger settlements</dt>
              <dd className="num">{report.ledgerCount}</dd>
            </div>
            <div>
              <dt>Bank file lines</dt>
              <dd className="num">{report.fileCount}</dd>
            </div>
            <div>
              <dt>Matched</dt>
              <dd className="num credit">{report.matches.length}</dd>
            </div>
            <div>
              <dt>Exceptions</dt>
              <dd className={`num ${report.exceptions.length ? 'debit' : ''}`}>{report.exceptions.length}</dd>
            </div>
          </dl>
          {report.exceptions.length === 0 ? (
            <p className="success">The ledger and the bank file agree.</p>
          ) : (
            <table>
              <thead>
                <tr>
                  <th>Exception</th>
                  <th>Reference</th>
                  <th>File line</th>
                  <th className="amount">Ledger</th>
                  <th className="amount">Bank file</th>
                </tr>
              </thead>
              <tbody>
                {report.exceptions.map((x, i) => (
                  <tr key={i}>
                    <td>{EXCEPTION_LABELS[x.type]}</td>
                    <td className="num">{x.reference}</td>
                    <td className="num">{x.fileLine ?? '—'}</td>
                    <td className="amount num">{x.ledgerAmountPaise === null ? '—' : formatPaise(x.ledgerAmountPaise)}</td>
                    <td className="amount num">{x.fileAmountPaise === null ? '—' : formatPaise(x.fileAmountPaise)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </>
      )}
    </section>
  )
}
