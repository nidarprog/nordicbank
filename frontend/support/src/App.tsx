import { useEffect, useState } from 'react'
import { logout, me, NotLoggedIn } from './api'
import { AccessList } from './AccessList'
import { AuditLog } from './AuditLog'

type State = { kind: 'loading' } | { kind: 'loggedOut'; loginFailed: boolean } | { kind: 'loggedIn'; name: string }

const tabs = [
  { id: 'kunder', label: 'Kundetilgang' },
  { id: 'tilsyn', label: 'Tilsyn' },
] as const

type Tab = (typeof tabs)[number]['id']

export function App() {
  const [state, setState] = useState<State>({ kind: 'loading' })
  const [tab, setTab] = useState<Tab>(window.location.hash === '#tilsyn' ? 'tilsyn' : 'kunder')

  useEffect(() => {
    const loginFailed = new URLSearchParams(window.location.search).get('login') === 'failed'
    if (loginFailed) window.history.replaceState(null, '', '/')
    me()
      .then((answer) => setState(answer.ok ? { kind: 'loggedIn', name: answer.value.name } : { kind: 'loggedOut', loginFailed }))
      .catch((error) => {
        if (!(error instanceof NotLoggedIn)) console.error(error)
        setState({ kind: 'loggedOut', loginFailed })
      })
  }, [])

  const onLoggedOut = () => setState({ kind: 'loggedOut', loginFailed: false })

  if (state.kind === 'loading') return <div className="page">Laster ...</div>
  if (state.kind === 'loggedOut') {
    return (
      <div className="page">
        <header>
          <h1>NordicBank kundestøtte</h1>
        </header>
        <main>
          {state.loginFailed && <p className="problem">Innloggingen gikk ikke. Prøv igjen.</p>}
          <p>For ansatte i kundestøtte og tilsyn. Du logger inn med passord og engangskode.</p>
          <a className="button" href="/login">
            Logg inn
          </a>
        </main>
      </div>
    )
  }

  return (
    <div className="page">
      <header>
        <h1>NordicBank kundestøtte</h1>
        <div className="user">
          {state.name}{' '}
          <button className="secondary" onClick={() => logout().finally(onLoggedOut)}>
            Logg ut
          </button>
        </div>
      </header>
      <nav className="tabs">
        {tabs.map((t) => (
          <a key={t.id} href={`#${t.id}`} className={t.id === tab ? 'active' : ''} onClick={() => setTab(t.id)}>
            {t.label}
          </a>
        ))}
      </nav>
      <main>
        {tab === 'kunder' && <AccessList onLoggedOut={onLoggedOut} />}
        {tab === 'tilsyn' && <AuditLog onLoggedOut={onLoggedOut} />}
      </main>
    </div>
  )
}

// What a refusal from account-service means for the person in front of the screen.
export function explain(error: string): string {
  switch (error) {
    case 'access_denied':
      return 'Du har ikke tilgang til dette.'
    case 'mfa_required':
      return 'Du må logge inn med engangskode.'
    case 'no_access':
      return 'Kunden har ikke gitt tilgang, eller tilgangen er over.'
    case 'access_not_possible':
      return 'Det går ikke å be om tilgang til den kontoen.'
    case 'invalid_request':
      return 'Sjekk feltene. Begrunnelsen må være 10 til 200 tegn, og saksnummeret 3 til 40 bokstaver, tall eller bindestrek.'
    default:
      return 'Noe gikk galt. Prøv igjen.'
  }
}
