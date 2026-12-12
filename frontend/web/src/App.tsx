import { useEffect, useState } from 'react'
import { accounts, logout, me, NotLoggedIn, paymentLimit, type Account, type PaymentLimit } from './api'
import { Activity } from './Activity'
import { Apps } from './Apps'
import { hasDraft } from './drafts'
import { followIncoming, type Incoming } from './incoming'
import { History } from './History'
import { Payees } from './Payees'
import { LimitForm, PENDING_LIMIT } from './LimitForm'
import { formatMoney, sameAmount, sum } from './money'
import { PaymentForm, PENDING } from './PaymentForm'
import { SupportRequests } from './SupportRequests'
import { applyTheme, savedTheme, type Theme } from './theme'

type State =
  | { kind: 'loading' }
  | { kind: 'loggedOut'; loginFailed: boolean }
  | { kind: 'loggedIn'; name: string; accounts: Account[]; limit: PaymentLimit; syncing: boolean }
  | { kind: 'error' }

const tabs = [
  { id: 'oversikt', label: 'Oversikt' },
  { id: 'betale', label: 'Betale' },
  { id: 'overfore', label: 'Overføre' },
  { id: 'historikk', label: 'Historikk' },
  { id: 'mottakere', label: 'Mottakere' },
  { id: 'aktivitet', label: 'Aktivitet' },
  { id: 'apper', label: 'Apper' },
  { id: 'innstillinger', label: 'Innstillinger' },
] as const

type Tab = (typeof tabs)[number]['id']

// The tab is in the address, so back and reload keep it. After a new login the browser comes back to "/"
// without it, so a waiting draft decides which tab to open.
function tabFromAddress(): Tab {
  const hash = window.location.hash.slice(1)
  const known = tabs.find((tab) => tab.id === hash)
  if (known) return known.id
  if (hasDraft(PENDING.payment)) return 'betale'
  if (hasDraft(PENDING.transfer)) return 'overfore'
  if (hasDraft(PENDING_LIMIT)) return 'innstillinger'
  return 'oversikt'
}

export function App() {
  const [state, setState] = useState<State>({ kind: 'loading' })
  const [paidCount, setPaidCount] = useState(0)
  const [tab, setTab] = useState<Tab>(tabFromAddress)
  const [notices, setNotices] = useState<(Incoming & { id: number })[]>([])
  const loggedIn = state.kind === 'loggedIn'

  useEffect(() => {
    const loginFailed = new URLSearchParams(window.location.search).get('login') === 'failed'
    if (loginFailed) window.history.replaceState(null, '', '/')
    Promise.all([me(), accounts(), paymentLimit()])
      .then(([user, list, limit]) => {
        if (limit === null) throw new Error('no payment limit')
        setState({ kind: 'loggedIn', name: user?.name ?? '', accounts: list ?? [], limit, syncing: false })
      })
      .catch((error) => setState(error instanceof NotLoggedIn ? { kind: 'loggedOut', loginFailed } : { kind: 'error' }))
  }, [])

  useEffect(() => {
    const follow = () => setTab(tabFromAddress())
    window.addEventListener('hashchange', follow)
    return () => window.removeEventListener('hashchange', follow)
  }, [])

  // While logged in the page hears about money coming in, shows a notice and reads the balances again.
  useEffect(() => {
    if (!loggedIn) return
    const stop = new AbortController()
    let next = 0
    followIncoming((incoming) => {
      const id = next++
      setNotices((shown) => [...shown, { ...incoming, id }])
      setTimeout(() => setNotices((shown) => shown.filter((notice) => notice.id !== id)), 10000)
      void afterPayment()
    }, stop.signal)
    return () => stop.abort()
  }, [loggedIn])

  // The ledger books a payment a moment after account-service. Reload until they agree, for up to ten seconds.
  async function afterPayment() {
    setPaidCount((count) => count + 1)
    for (let attempt = 0; attempt < 10; attempt++) {
      const list = await accounts().catch(() => null)
      if (list === null) break
      const inSync = list.every((account) => sameAmount(account.balance, account.ledgerBalance))
      setState((current) => (current.kind === 'loggedIn' ? { ...current, accounts: list, syncing: !inSync } : current))
      if (inSync) return
      await new Promise((resolve) => setTimeout(resolve, 1000))
    }
    setState((current) => (current.kind === 'loggedIn' ? { ...current, syncing: false } : current))
  }

  async function onLogout() {
    await logout().catch(() => null)
    setState({ kind: 'loggedOut', loginFailed: false })
  }

  const loggedOut = () => setState({ kind: 'loggedOut', loginFailed: false })

  return (
    <div className="page">
      <header>
        <h1>NordicBank</h1>
        {state.kind === 'loggedIn' && (
          <div className="user">
            <span>{state.name}</span>
            <button className="secondary" onClick={onLogout}>
              Logg ut
            </button>
          </div>
        )}
      </header>
      {state.kind === 'loggedIn' && (
        <nav className="tabs no-print">
          {tabs.map((item) => (
            <a key={item.id} href={`#${item.id}`} className={item.id === tab ? 'active' : undefined}>
              {item.label}
            </a>
          ))}
        </nav>
      )}
      {loggedIn && notices.length > 0 && (
        <div className="notices no-print" role="status">
          {notices.map((notice) => (
            <div className="notice" key={notice.id}>
              <span>
                <strong>{formatMoney(notice.amount)}</strong> kom inn på <span className="iban">{notice.toIban}</span>{' '}
                fra <span className="iban">{notice.fromIban}</span>
              </span>
              <button
                className="secondary"
                aria-label="Lukk"
                onClick={() => setNotices((shown) => shown.filter((other) => other.id !== notice.id))}
              >
                Lukk
              </button>
            </div>
          ))}
        </div>
      )}
      {state.kind === 'loggedIn' && <SupportRequests onLoggedOut={loggedOut} />}
      <main>
        {state.kind === 'loading' && <p>Laster...</p>}
        {state.kind === 'error' && <p className="problem">Noe gikk galt. Prøv igjen litt senere.</p>}
        {state.kind === 'loggedOut' && <LoggedOut loginFailed={state.loginFailed} />}
        {state.kind === 'loggedIn' && (
          <>
            {tab === 'oversikt' && <Accounts accounts={state.accounts} syncing={state.syncing} />}
            {(tab === 'betale' || tab === 'overfore') && (
              <PaymentForm
                key={tab}
                mode={tab === 'betale' ? 'payment' : 'transfer'}
                accounts={state.accounts}
                limit={state.limit.limit}
                onPaid={afterPayment}
                onLoggedOut={loggedOut}
              />
            )}
            {(tab === 'betale' || tab === 'overfore') && (
              <Accounts accounts={state.accounts} syncing={state.syncing} compact />
            )}
            {tab === 'historikk' && <History accounts={state.accounts} version={paidCount} onLoggedOut={loggedOut} />}
            {tab === 'mottakere' && <Payees onLoggedOut={loggedOut} />}
            {tab === 'aktivitet' && <Activity onLoggedOut={loggedOut} />}
            {tab === 'apper' && <Apps onLoggedOut={loggedOut} />}
            {tab === 'innstillinger' && (
              <>
                <LimitForm
                  limit={state.limit}
                  onChanged={(limit) =>
                    setState((current) => (current.kind === 'loggedIn' ? { ...current, limit } : current))
                  }
                  onLoggedOut={loggedOut}
                />
                <ThemeChoice />
              </>
            )}
          </>
        )}
      </main>
    </div>
  )
}

function LoggedOut({ loginFailed }: { loginFailed: boolean }) {
  return (
    <section className="login">
      {loginFailed && <p className="problem">Innloggingen ble avbrutt. Prøv igjen.</p>}
      <p>Logg inn for å se kontoene dine.</p>
      <a className="button" href="/login">
        Logg inn
      </a>
    </section>
  )
}

function Accounts({ accounts, syncing, compact = false }: { accounts: Account[]; syncing: boolean; compact?: boolean }) {
  const total = sum(accounts.map((account) => account.balance))
  return (
    <section>
      <h2>{compact ? 'Saldo nå' : 'Kontoer'}</h2>
      <div className="cards">
        {accounts.map((account) => (
          <div className="card" key={account.id}>
            <div className="card-name">{account.name}</div>
            <div className="iban">{account.iban}</div>
            <div className="card-balance">{formatMoney(account.balance)}</div>
            {!compact && (
              <div className="card-ledger">
                {sameAmount(account.balance, account.ledgerBalance) ? (
                  <span className="ok">Hovedboka stemmer</span>
                ) : syncing ? (
                  <span>Hovedboka oppdateres...</span>
                ) : (
                  <span className="problem">
                    {account.ledgerBalance
                      ? `Avvik i hovedboka: ${formatMoney(account.ledgerBalance)}`
                      : 'Ikke i hovedboka'}
                  </span>
                )}
              </div>
            )}
          </div>
        ))}
      </div>
      {!compact && total && (
        <p className="total">
          Til sammen: <strong>{formatMoney(total)}</strong>
        </p>
      )}
      {!compact && (
        <p className="note">
          Saldoen kommer fra account-service. Linjen under hver konto viser om summen av posteringene i ledger-service
          er den samme.
        </p>
      )}
    </section>
  )
}

function ThemeChoice() {
  const [theme, setTheme] = useState<Theme>(savedTheme)

  function choose(next: Theme) {
    setTheme(next)
    applyTheme(next)
  }

  return (
    <section>
      <h2>Utseende</h2>
      <div className="choice">
        {(
          [
            ['system', 'Som systemet'],
            ['light', 'Lyst'],
            ['dark', 'Mørkt'],
          ] as const
        ).map(([value, label]) => (
          <label key={value}>
            <input type="radio" name="theme" checked={theme === value} onChange={() => choose(value)} />
            {label}
          </label>
        ))}
      </div>
    </section>
  )
}
