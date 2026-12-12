import { useEffect, useState } from 'react'
import { connectedApps, NotLoggedIn, withdrawApp, type ConnectedApp } from './api'

type Status = { kind: 'loading' } | { kind: 'idle' } | { kind: 'done'; text: string } | { kind: 'failed'; text: string }

const when = (at: string) => new Date(at).toLocaleDateString('nb-NO', { dateStyle: 'medium' })

// Apps outside the bank the customer has let in, with what they may do in the same words as Keycloak's consent
// screen, so it reads like what the customer said yes to. Withdrawing one means it has to ask again next time. A token
// it already has works until it runs out, five minutes at most.
export function Apps({ onLoggedOut }: { onLoggedOut: () => void }) {
  const [apps, setApps] = useState<ConnectedApp[]>([])
  const [status, setStatus] = useState<Status>({ kind: 'loading' })

  function failed(error: unknown, text: string) {
    if (error instanceof NotLoggedIn) onLoggedOut()
    else setStatus({ kind: 'failed', text })
  }

  async function load() {
    try {
      setApps((await connectedApps()) ?? [])
      setStatus((current) => (current.kind === 'loading' ? { kind: 'idle' } : current))
    } catch (error) {
      failed(error, 'Fikk ikke hentet appene. Prøv igjen.')
    }
  }

  useEffect(() => {
    void load()
  }, [])

  async function withdraw(app: ConnectedApp) {
    try {
      await withdrawApp(app.clientId)
      setStatus({ kind: 'done', text: `${app.name} har ikke lenger tilgang.` })
      await load()
    } catch (error) {
      failed(error, 'Tilgangen ble ikke trukket tilbake. Prøv igjen.')
    }
  }

  return (
    <section>
      <h2>Apper med tilgang</h2>
      {apps.length > 0 && (
        <table className="stack">
          <thead>
            <tr>
              <th>App</th>
              <th>Kan</th>
              <th>Gitt</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {apps.map((app) => (
              <tr key={app.clientId}>
                <td data-label="App">{app.name}</td>
                <td data-label="Kan">{app.scopes.join(', ')}</td>
                <td data-label="Gitt">{app.grantedAt ? when(app.grantedAt) : ''}</td>
                <td className="amount">
                  <button className="secondary" onClick={() => withdraw(app)}>
                    Trekk tilbake
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {status.kind !== 'loading' && apps.length === 0 && <p>Ingen apper utenfor banken har tilgang til kontoene dine.</p>}
      <p className="note">
        En app du trekker tilbake må spørre deg på nytt neste gang. Den kan bruke tilgangen den allerede har i inntil
        fem minutter.
      </p>
      {status.kind === 'loading' && <p>Laster...</p>}
      {status.kind === 'done' && <p className="ok">{status.text}</p>}
      {status.kind === 'failed' && <p className="problem">{status.text}</p>}
    </section>
  )
}
