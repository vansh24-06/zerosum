import { useCallback, useEffect, useState } from 'react'
import type { AccountSummary, Balance, StatementEntry, StatementPage } from '../api'
import { useAuth } from '../auth'
import { ErrorMessage, formatDateTime } from '../components'
import { formatPaise } from '../money'
import { Link } from '../router'
import { usePaged } from '../usePaged'

/** Statement lines per "Load more". Small on purpose, so paging is visible; the API allows up to 200. */
export const STATEMENT_PAGE_SIZE = 20

type Account = Omit<AccountSummary, 'balancePaise'>

export function WalletPage({ id }: { id: number }) {
  const { call } = useAuth()
  const [account, setAccount] = useState<Account | null>(null)
  const [balance, setBalance] = useState<Balance | null>(null)
  const [error, setError] = useState<unknown>(null)

  useEffect(() => {
    let current = true
    setAccount(null)
    setBalance(null)
    setError(null)
    Promise.all([call<Account>(`/accounts/${id}`), call<Balance>(`/accounts/${id}/balance`)])
      .then(([a, b]) => {
        if (!current) return
        setAccount(a.data)
        setBalance(b.data)
      })
      .catch((e) => current && setError(e))
    return () => {
      current = false
    }
  }, [call, id])

  const loadPage = useCallback(
    async (cursor: number | null) => {
      const query = new URLSearchParams({ limit: String(STATEMENT_PAGE_SIZE) })
      if (cursor !== null) query.set('cursor', String(cursor))
      const { data } = await call<StatementPage>(`/accounts/${id}/entries?${query}`)
      return { items: data.entries, nextCursor: data.nextCursor }
    },
    [call, id],
  )
  const statement = usePaged(loadPage, String(id))

  return (
    <>
      <p>
        <Link to="/">← My wallets</Link>
      </p>
      <ErrorMessage error={error} />
      {account && balance && (
        <section className="card">
          <div className="page-head">
            <div>
              <h2>{account.name}</h2>
              <p className="hint">
                Wallet #{account.id}: give this number to anyone who wants to pay you.
              </p>
            </div>
            <p className="balance big num">{formatPaise(balance.balancePaise)}</p>
          </div>
          <Link to={`/send?from=${account.id}`}>Send money from this wallet →</Link>
        </section>
      )}

      <section className="card">
        <h3>Statement</h3>
        <ErrorMessage error={statement.error} />
        {statement.loaded && statement.items.length === 0 && <p className="empty">No transactions yet.</p>}
        {statement.items.length > 0 && (
          <table>
            <thead>
              <tr>
                <th>Date</th>
                <th>Description</th>
                <th>Transaction</th>
                <th className="amount">Amount</th>
              </tr>
            </thead>
            <tbody>
              {statement.items.map((e) => (
                <StatementRow key={e.id} entry={e} creditIncreases={!account || creditNormal(account.type)} />
              ))}
            </tbody>
          </table>
        )}
        {statement.hasMore && (
          <div className="more">
            <button onClick={statement.loadMore} disabled={statement.loading}>
              {statement.loading ? 'Loading…' : 'Load more'}
            </button>
          </div>
        )}
      </section>
    </>
  )
}

/** Wallets are LIABILITY accounts, where a CREDIT is money in. ASSET and EXPENSE accounts work the other way. */
function creditNormal(type: Account['type']): boolean {
  return type !== 'ASSET' && type !== 'EXPENSE'
}

function StatementRow({ entry, creditIncreases }: { entry: StatementEntry; creditIncreases: boolean }) {
  const moneyIn = (entry.direction === 'CREDIT') === creditIncreases
  return (
    <tr>
      <td className="num">{formatDateTime(entry.createdAt)}</td>
      <td>{entry.description}</td>
      <td className="num">#{entry.transactionId}</td>
      <td className={`amount num ${moneyIn ? 'credit' : 'debit'}`}>
        {moneyIn ? '+' : '−'}
        {formatPaise(entry.amountPaise)}
      </td>
    </tr>
  )
}
