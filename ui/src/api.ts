// Thin wrapper around fetch for the Zerosum API. Every call goes to /api/..., which the Vite dev server
// (and nginx in Docker) forwards to the Spring app. Money is always integer paise here; only the UI
// formats it as rupees (see money.ts).

/**
 * The API answered with an error. Spring sends RFC 9457 "problem details": {title, status, detail}. Risk
 * refusals add a stable `code` (the rule, e.g. "DAILY_LIMIT") to switch on; `detail` is for people.
 */
export class ApiError extends Error {
  readonly status: number
  readonly title: string
  readonly code: string | undefined

  constructor(status: number, title: string, detail: string, code?: string) {
    super(detail)
    this.name = 'ApiError'
    this.status = status
    this.title = title
    this.code = code
  }
}

/** The request never got an answer (server down, connection dropped, timeout). It may or may not have run. */
export class NetworkError extends Error {
  constructor(cause: unknown) {
    super('Could not reach the server. Check your connection and try again.', { cause })
    this.name = 'NetworkError'
  }
}

export interface RequestOptions {
  method?: string
  body?: unknown
  headers?: Record<string, string>
  token?: string | null
}

export interface ApiResponse<T> {
  data: T
  status: number
  headers: Headers
}

export async function apiRequest<T>(path: string, options: RequestOptions = {}): Promise<ApiResponse<T>> {
  const headers: Record<string, string> = { Accept: 'application/json', ...options.headers }
  if (options.body !== undefined) headers['Content-Type'] = 'application/json'
  if (options.token) headers.Authorization = `Bearer ${options.token}`

  let response: Response
  try {
    response = await fetch(`/api${path}`, {
      method: options.method ?? 'GET',
      headers,
      body: options.body === undefined ? undefined : JSON.stringify(options.body),
    })
  } catch (e) {
    throw new NetworkError(e)
  }

  const text = await response.text()
  const json = text ? safeJson(text) : undefined
  if (!response.ok) {
    const code = typeof json?.code === 'string' ? json.code : undefined
    throw new ApiError(response.status, json?.title ?? response.statusText, errorDetail(response.status, json), code)
  }
  return { data: json as T, status: response.status, headers: response.headers }
}

function safeJson(text: string): any {
  try {
    return JSON.parse(text)
  } catch {
    return undefined
  }
}

function errorDetail(status: number, json: any): string {
  if (typeof json?.detail === 'string' && json.detail) return json.detail
  if (status === 401) return 'You need to log in.'
  if (status === 403) return 'You are not allowed to do that.'
  if (status >= 500) return 'The server had a problem. Please try again.'
  return `Request failed (${status}).`
}

// ---- Response shapes (mirror the Java records) ----

export interface Token {
  accessToken: string
  tokenType: string
  expiresIn: number
}

/** A keyset page: pass nextCursor back as ?cursor= for the next page; null on the last page. */
export interface Page<T, C = number> {
  items: T[]
  nextCursor: C | null
}

export interface AccountSummary {
  id: number
  code: string
  name: string
  type: 'ASSET' | 'LIABILITY' | 'EQUITY' | 'INCOME' | 'EXPENSE'
  currency: string
  ownerUserId: number | null
  createdAt: string
  balancePaise: number
}

export interface Balance {
  accountId: number
  balancePaise: number
  display: string
  currency: string
}

export interface StatementEntry {
  id: number
  transactionId: number
  accountId: number
  direction: 'DEBIT' | 'CREDIT'
  amountPaise: number
  createdAt: string
  description: string
}

export interface StatementPage {
  entries: StatementEntry[]
  nextCursor: number | null
}

export type TransferStatus = 'PENDING' | 'COMPLETED' | 'FAILED' | 'REVERSED'

export interface Transfer {
  id: number
  idempotencyKey: string
  fromAccountId: number
  toAccountId: number
  amountPaise: number
  description: string
  hold: boolean
  status: TransferStatus
  ledgerTransactionId: number
  createdAt: string
  holdExpiresAt: string | null
}

export interface TransferEvent {
  id: number
  transferId: number
  fromStatus: TransferStatus | null
  toStatus: TransferStatus
  reason: string | null
  ledgerTransactionId: number
  createdAt: string
}

export interface ReconciliationSummary {
  businessDate: string
  fileName: string
  ledgerCount: number
  fileCount: number
  matchCount: number
  exceptionCount: number
  runCount: number
  lastRunAt: string
}

export interface ReconciliationReport {
  businessDate: string
  fileName: string
  fileSha256: string
  ledgerCount: number
  fileCount: number
  runCount: number
  lastRunAt: string
  matches: { reference: string; transferEventId: number; fileLine: number; amountPaise: number }[]
  exceptions: {
    type: 'MISSING_IN_FILE' | 'MISSING_IN_LEDGER' | 'AMOUNT_MISMATCH' | 'DUPLICATE_IN_FILE'
    reference: string
    transferEventId: number | null
    fileLine: number | null
    ledgerAmountPaise: number | null
    fileAmountPaise: number | null
  }[]
}

/** Why a risk check refused a transfer (the 422's `code`). */
export type RiskRule = 'TRANSFERS_PAUSED' | 'WALLET_FROZEN' | 'MAX_AMOUNT' | 'VELOCITY' | 'DAILY_LIMIT' | 'NEW_PAYEE_CAP'

/** One refused transfer. userId is null for internal (back-office) callers. */
export interface RiskDecision {
  id: number
  userId: number | null
  fromAccountId: number
  toAccountId: number
  amountPaise: number
  idempotencyKey: string
  rule: RiskRule
  reason: string
  createdAt: string
}

/** One kill-switch change: a wallet frozen/unfrozen (accountId set) or transfers paused/resumed (null). */
export interface SwitchEvent {
  id: number
  accountId: number | null
  on: boolean
  adminUserId: number
  reason: string
  createdAt: string
}

/** A switch after a request: on = frozen / paused; changed = false if it was already in that state. */
export interface SwitchState {
  accountId: number | null
  on: boolean
  changed: boolean
  lastChange: SwitchEvent | null
}

export interface RiskStatus {
  transfers: SwitchState
  frozenWallets: SwitchEvent[]
}
