import { useEffect, useState } from 'react'
import { activity, NotLoggedIn, type ActivityEntry } from './api'
import { formatMoney } from './money'

const when = (at: string) => new Date(at).toLocaleString('nb-NO', { dateStyle: 'short', timeStyle: 'medium' })

const actions: Record<string, string> = {
  payment: 'Betaling',
  payment_limit: 'Grense for betalinger',
  payee_added: 'Mottaker lagret',
  payee_removed: 'Mottaker fjernet',
  support_access_requested: 'Kundestøtte ba om tilgang',
  support_access_granted: 'Du ga kundestøtte tilgang',
  support_access_denied: 'Du avslo kundestøtte',
  support_access_ended: 'Tilgang for kundestøtte avsluttet',
  support_data_viewed: 'Kundestøtte så på',
}

const outcomes: Record<string, string> = {
  done: 'Utført',
  refused: 'Avvist',
  needs_login: 'Krevde ny innlogging',
}

const clients: Record<string, string> = {
  'customer-portal': 'Nettbanken',
  'fintech-simulator': 'Fintech-appen',
  'support-portal': 'Kundestøtte',
}

function describe(entry: ActivityEntry): string {
  const d = entry.details
  const currency = d.currency ?? 'NOK'
  if (entry.action === 'payment') {
    const amount = d.amount ? formatMoney({ amount: d.amount, currency }) : ''
    return [amount, d.from && `fra ${d.from}`, d.to && `til ${d.to}`].filter(Boolean).join(' ')
  }
  if (entry.action === 'payment_limit' && d.limit) {
    const from = d.before ? `fra ${formatMoney({ amount: d.before, currency })} ` : ''
    return `${from}til ${formatMoney({ amount: d.limit, currency })}`
  }
  if (entry.action.startsWith('support_')) return supportDetails(entry)
  return ''
}

type Status = { kind: 'loading' } | { kind: 'idle'; entries: ActivityEntry[] } | { kind: 'failed' }

// What has been done in the customer's name, from the audit log in account-service. Also what was refused,
// and through which app, so the customer can see if someone else has used their login.
export function Activity({ onLoggedOut }: { onLoggedOut: () => void }) {
  const [status, setStatus] = useState<Status>({ kind: 'loading' })

  useEffect(() => {
    let current = true
    activity()
      .then((entries) => current && setStatus({ kind: 'idle', entries: entries ?? [] }))
      .catch((error) => {
        if (!current) return
        if (error instanceof NotLoggedIn) onLoggedOut()
        else setStatus({ kind: 'failed' })
      })
    return () => {
      current = false
    }
  }, [])

  return (
    <section>
      <h2>Aktivitet</h2>
      <p className="note">
        Alt som er gjort i ditt navn de siste gangene, også det som ble avvist. Ser du noe du ikke kjenner igjen, bør
        du bytte passord.
      </p>
      {status.kind === 'loading' && <p>Laster...</p>}
      {status.kind === 'failed' && <p className="problem">Fikk ikke hentet aktiviteten. Prøv igjen.</p>}
      {status.kind === 'idle' && status.entries.length === 0 && <p>Ingen aktivitet ennå.</p>}
      {status.kind === 'idle' && status.entries.length > 0 && (
        <table className="stack">
          <thead>
            <tr>
              <th>Tidspunkt</th>
              <th>Hva</th>
              <th>Detaljer</th>
              <th>Resultat</th>
              <th>Via</th>
            </tr>
          </thead>
          <tbody>
            {status.entries.map((entry, i) => (
              <tr key={`${entry.at}-${i}`}>
                <td data-label="Tidspunkt">{when(entry.at)}</td>
                <td data-label="Hva">{actions[entry.action] ?? entry.action}</td>
                <td data-label="Detaljer">{describe(entry)}</td>
                <td data-label="Resultat" className={entry.outcome === 'done' ? 'ok' : 'problem'}>
                  {outcomes[entry.outcome] ?? entry.outcome}
                  {entry.details.reason && ` (${entry.details.reason})`}
                </td>
                <td data-label="Via">{clients[entry.client] ?? entry.client}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  )
}

const seen: Record<string, string> = { accounts: 'kontoene', payments: 'betalingene' }

// Who in support, what they looked at, and why they asked.
function supportDetails(entry: ActivityEntry): string {
  const d = entry.details
  const what = d.what && `${seen[d.what] ?? d.what}${d.account ? ` på ${d.account}` : ''}`
  const until = d.until && `til ${new Date(d.until).toLocaleTimeString('nb-NO', { timeStyle: 'short' })}`
  const why = d.reason && entry.outcome === 'done' && `grunn: ${d.reason}`
  return [d.staff, what, until, d.case && `sak ${d.case}`, why].filter(Boolean).join(', ')
}
