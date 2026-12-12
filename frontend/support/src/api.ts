// All calls go to the support backend on the same origin. The session cookie is HttpOnly, so this code never
// sees it or any token. The X-CSRF header tells the backend the call comes from this page. What staff may see
// is decided by account-service, not here.

export type Money = { amount: string; currency: string }

export type Access = {
  id: string
  staffName: string
  reason: string
  caseRef: string
  status: 'requested' | 'granted' | 'denied' | 'ended' | 'expired'
  requestedAt: string
  answerBy: string
  expiresAt: string | null
}

export type CustomerAccount = { id: string; iban: string; name: string; balance: Money }

export type Payment = {
  id: string
  direction: string
  amount: Money
  counterpartIban: string
  createdAt: string
}

export type PaymentPage = { payments: Payment[]; next: string | null }

export type AuditEntry = {
  id: number
  at: string
  actor: string
  client: string
  action: string
  outcome: string
  details: Record<string, string>
  hash: string
}

export class NotLoggedIn extends Error {}

export type Result<T> = { ok: true; value: T } | { ok: false; error: string }

async function call<T>(method: string, path: string, body?: unknown): Promise<Result<T>> {
  const response = await fetch(path, {
    method,
    credentials: 'same-origin',
    headers: body === undefined ? { 'X-CSRF': '1' } : { 'X-CSRF': '1', 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  if (response.status === 401) throw new NotLoggedIn()
  const json = (await response.json().catch(() => null)) as unknown
  if (!response.ok) {
    const error = (json as { error?: string } | null)?.error ?? `status_${response.status}`
    return { ok: false, error }
  }
  return { ok: true, value: json as T }
}

export const me = () => call<{ name: string }>('GET', '/api/me')
export const logout = () => fetch('/logout', { method: 'POST', credentials: 'same-origin', headers: { 'X-CSRF': '1' } })

export const myAccess = () => call<Access[]>('GET', '/api/support/access')
export const askForAccess = (iban: string, reason: string, caseRef: string) =>
  call<Access>('POST', '/api/support/access', { iban, reason, caseRef })
export const endAccess = (id: string) => call<Access>('DELETE', `/api/support/access/${id}`)
export const customerAccounts = (id: string) => call<CustomerAccount[]>('GET', `/api/support/access/${id}/accounts`)
export const customerPayments = (id: string, account: string) =>
  call<PaymentPage>('GET', `/api/support/access/${id}/accounts/${account}/payments`)

export const auditLog = (person: string, before?: number) => {
  const query = new URLSearchParams()
  if (person) query.set('person', person)
  if (before !== undefined) query.set('before', String(before))
  const text = query.toString()
  return call<AuditEntry[]>('GET', '/api/audit' + (text ? `?${text}` : ''))
}
export const auditCheck = () => call<{ status: string; entries: number; brokenAt: number | null }>('GET', '/api/audit/check')
