// All calls go to the portal on the same origin. The session cookie is HttpOnly, so this code never
// sees it or any token. The X-CSRF header tells the portal the call comes from this page.

export type Money = { amount: string; currency: string }

export type Account = {
  id: string
  iban: string
  name: string
  balance: Money
  ledgerBalance: Money | null
}

export class NotLoggedIn extends Error {}

async function call<T>(method: string, path: string): Promise<T | null> {
  const response = await fetch(path, {
    method,
    credentials: 'same-origin',
    headers: { 'X-CSRF': '1' },
  })
  if (response.status === 401) throw new NotLoggedIn()
  if (!response.ok) throw new Error(`${path} answered ${response.status}`)
  return response.status === 204 ? null : ((await response.json()) as T)
}

export const me = () => call<{ name: string }>('GET', '/api/me')
export const accounts = () => call<Account[]>('GET', '/api/accounts')
export const logout = () => call<null>('POST', '/logout')

export type PaymentInput = {
  fromIban: string
  toIban: string
  amount: string
  currency: string
  message?: string
}

export const STEP_UP = 'insufficient_user_authentication'

// Sends the customer to Keycloak to type the password again. Used when a STEP_UP error comes back.
export function logInAgain() {
  window.location.assign('/login?step_up=1')
}

// The error code from a refused call. A 401 with STEP_UP means the login is too old for this, not that
// the session is gone.
async function refusal(response: Response): Promise<{ ok: false; error: string }> {
  const body = (await response.json().catch(() => ({}))) as { error?: string }
  if (response.status === 401 && body.error !== STEP_UP) throw new NotLoggedIn()
  return { ok: false, error: body.error ?? `status_${response.status}` }
}

export type PaymentResult = { ok: true; replayed: boolean } | { ok: false; error: string }

// The key is made by the caller, once per payment. Sending the same key again after a network error
// gives back the first result instead of paying twice.
export async function pay(payment: PaymentInput, idempotencyKey: string): Promise<PaymentResult> {
  const response = await fetch('/api/payments', {
    method: 'POST',
    credentials: 'same-origin',
    headers: { 'X-CSRF': '1', 'Idempotency-Key': idempotencyKey, 'Content-Type': 'application/json' },
    body: JSON.stringify(payment),
  })
  if (response.status === 201) {
    return { ok: true, replayed: response.headers.get('Idempotent-Replayed') === 'true' }
  }
  return refusal(response)
}

// Payments above limit need a new login. The customer can lower it, and raise it again up to bankLimit.
export type PaymentLimit = { limit: Money; bankLimit: Money }

export const paymentLimit = () => call<PaymentLimit>('GET', '/api/payment-limit')

export type LimitResult = { ok: true; limit: PaymentLimit } | { ok: false; error: string }

export async function setPaymentLimit(amount: string): Promise<LimitResult> {
  const response = await fetch('/api/payment-limit', {
    method: 'PUT',
    credentials: 'same-origin',
    headers: { 'X-CSRF': '1', 'Content-Type': 'application/json' },
    body: JSON.stringify({ amount }),
  })
  if (response.ok) return { ok: true, limit: (await response.json()) as PaymentLimit }
  return refusal(response)
}

// One payment as the chosen account sees it. IN is money that came in, OUT is money that went out.
export type HistoryEntry = {
  id: string
  direction: 'IN' | 'OUT'
  counterpartIban: string
  amount: Money
  message: string | null
  createdAt: string
}

// next is null on the last page. Otherwise it is passed back to get the payments before these.
export type HistoryPage = { payments: HistoryEntry[]; next: string | null }

export function paymentHistory(iban: string, before: string | null): Promise<HistoryPage | null> {
  const query = before ? `?before=${encodeURIComponent(before)}` : ''
  return call<HistoryPage>('GET', `/api/accounts/${encodeURIComponent(iban)}/payments${query}`)
}

// One line in the customer's own activity log. details are short values like amount, from, to and reason.
export type ActivityEntry = {
  at: string
  action: string
  outcome: string
  client: string
  details: Record<string, string>
}

export const activity = () => call<ActivityEntry[]>('GET', '/api/activity')

// An account number the customer has saved to pay again, with a name they chose.
export type Payee = { id: string; name: string; iban: string }

export const payees = () => call<Payee[]>('GET', '/api/payees')

export type PayeeResult = { ok: true; payee: Payee } | { ok: false; error: string }

export async function addPayee(name: string, iban: string): Promise<PayeeResult> {
  const response = await fetch('/api/payees', {
    method: 'POST',
    credentials: 'same-origin',
    headers: { 'X-CSRF': '1', 'Content-Type': 'application/json' },
    body: JSON.stringify({ name, iban }),
  })
  if (response.status === 201) return { ok: true, payee: (await response.json()) as Payee }
  return refusal(response)
}

export const removePayee = (id: string) => call<null>('DELETE', `/api/payees/${encodeURIComponent(id)}`)

// An app the customer has let in on Keycloak's consent screen, and what it was allowed.
export type ConnectedApp = { clientId: string; name: string; scopes: string[]; grantedAt: string | null }

export const connectedApps = () => call<ConnectedApp[]>('GET', '/api/apps')

export const withdrawApp = (clientId: string) => call<null>('DELETE', `/api/apps/${encodeURIComponent(clientId)}`)

// Customer support asking to see the customer's accounts. status is requested, granted, denied, ended or expired.
export type SupportRequest = {
  id: string
  staffName: string
  reason: string
  caseRef: string
  status: string
  requestedAt: string
  answerBy: string
  expiresAt: string | null
}

export const supportRequests = () => call<SupportRequest[]>('GET', '/api/support-requests')

export type SupportAnswerResult = { ok: true } | { ok: false; error: string }

// grant may come back with STEP_UP: saying yes needs a recent login.
export async function answerSupport(id: string, answer: 'grant' | 'deny' | 'end'): Promise<SupportAnswerResult> {
  const response = await fetch(`/api/support-requests/${encodeURIComponent(id)}/${answer}`, {
    method: 'POST',
    credentials: 'same-origin',
    headers: { 'X-CSRF': '1' },
  })
  if (response.ok) return { ok: true }
  return refusal(response)
}
