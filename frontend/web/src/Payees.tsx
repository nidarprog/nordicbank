import { useEffect, useState, type FormEvent } from 'react'
import { addPayee, NotLoggedIn, payees, removePayee, type Payee } from './api'

const reasons: Record<string, string> = {
  payee_exists: 'Du har allerede lagret det kontonummeret.',
  too_many_payees: 'Du kan ikke ha flere lagrede mottakere. Slett noen først.',
  invalid_request: 'Sjekk navnet og kontonummeret.',
  insufficient_scope: 'Innloggingen din gir ikke lov til å endre mottakere. Logg ut og inn igjen.',
  rate_limited: 'For mange forsøk på kort tid. Vent et minutt og prøv igjen.',
}

type Status = { kind: 'loading' } | { kind: 'idle' } | { kind: 'done'; text: string } | { kind: 'failed'; text: string }

// The saved payees, which the payment form offers to pick from. Saving one checks nothing about the account:
// a payment to it is checked like any other.
export function Payees({ onLoggedOut }: { onLoggedOut: () => void }) {
  const [list, setList] = useState<Payee[]>([])
  const [name, setName] = useState('')
  const [iban, setIban] = useState('')
  const [status, setStatus] = useState<Status>({ kind: 'loading' })

  function failed(error: unknown, text: string) {
    if (error instanceof NotLoggedIn) onLoggedOut()
    else setStatus({ kind: 'failed', text })
  }

  async function load() {
    try {
      setList((await payees()) ?? [])
      setStatus((current) => (current.kind === 'loading' ? { kind: 'idle' } : current))
    } catch (error) {
      failed(error, 'Fikk ikke hentet mottakerne. Prøv igjen.')
    }
  }

  useEffect(() => {
    void load()
  }, [])

  const cleanIban = iban.replace(/\s/g, '').toUpperCase()
  const valid = name.trim().length > 0 && /^[A-Z]{2}\d{2}[A-Z0-9]{11,30}$/.test(cleanIban)

  async function submit(event: FormEvent) {
    event.preventDefault()
    if (!valid) return
    try {
      const result = await addPayee(name.trim(), cleanIban)
      if (result.ok) {
        setName('')
        setIban('')
        setStatus({ kind: 'done', text: `${result.payee.name} er lagret.` })
        await load()
      } else {
        setStatus({ kind: 'failed', text: reasons[result.error] ?? 'Mottakeren ble ikke lagret.' })
      }
    } catch (error) {
      failed(error, 'Fikk ikke svar. Prøv igjen.')
    }
  }

  async function remove(payee: Payee) {
    try {
      await removePayee(payee.id)
      setStatus({ kind: 'done', text: `${payee.name} er slettet.` })
      await load()
    } catch (error) {
      failed(error, 'Mottakeren ble ikke slettet. Prøv igjen.')
    }
  }

  return (
    <section>
      <h2>Lagrede mottakere</h2>
      {list.length > 0 && (
        <table className="stack">
          <thead>
            <tr>
              <th>Navn</th>
              <th>Kontonummer</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {list.map((payee) => (
              <tr key={payee.id}>
                <td data-label="Navn">{payee.name}</td>
                <td data-label="Kontonummer" className="iban">
                  {payee.iban}
                </td>
                <td className="amount">
                  <button className="secondary" onClick={() => remove(payee)}>
                    Slett
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {status.kind !== 'loading' && list.length === 0 && <p>Du har ingen lagrede mottakere ennå.</p>}
      <h2>Ny mottaker</h2>
      <form className="payment" onSubmit={submit}>
        <label>
          Navn
          <input value={name} onChange={(e) => setName(e.target.value)} maxLength={70} />
        </label>
        <label>
          Kontonummer
          <input value={iban} onChange={(e) => setIban(e.target.value)} placeholder="NO03..." />
        </label>
        <button type="submit" disabled={!valid}>
          Lagre
        </button>
      </form>
      {status.kind === 'loading' && <p>Laster...</p>}
      {status.kind === 'done' && <p className="ok">{status.text}</p>}
      {status.kind === 'failed' && <p className="problem">{status.text}</p>}
    </section>
  )
}
