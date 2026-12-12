import { useEffect, useState } from 'react'
import { NotLoggedIn, paymentHistory, type Account, type HistoryEntry } from './api'
import { formatMoney } from './money'
import { Receipt } from './Receipt'

type Status = 'loading' | 'idle' | 'failed'

const when = (createdAt: string) =>
  new Date(createdAt).toLocaleString('nb-NO', { dateStyle: 'short', timeStyle: 'short' })

// version goes up after each payment, so the list is read again.
export function History({
  accounts,
  version,
  onLoggedOut,
}: {
  accounts: Account[]
  version: number
  onLoggedOut: () => void
}) {
  const [iban, setIban] = useState(accounts[0]?.iban ?? '')
  const [entries, setEntries] = useState<HistoryEntry[]>([])
  const [next, setNext] = useState<string | null>(null)
  const [status, setStatus] = useState<Status>('loading')
  const [search, setSearch] = useState('')
  const [chosen, setChosen] = useState<HistoryEntry | null>(null)

  function failed(error: unknown) {
    if (error instanceof NotLoggedIn) onLoggedOut()
    else setStatus('failed')
  }

  useEffect(() => {
    if (!iban) return
    // An answer for an account the customer has already left is thrown away.
    let current = true
    setStatus('loading')
    setChosen(null)
    paymentHistory(iban, null)
      .then((page) => {
        if (!current) return
        setEntries(page?.payments ?? [])
        setNext(page?.next ?? null)
        setStatus('idle')
      })
      .catch((error) => current && failed(error))
    return () => {
      current = false
    }
  }, [iban, version])

  async function older() {
    if (!next) return
    setStatus('loading')
    try {
      const page = await paymentHistory(iban, next)
      setEntries((shown) => [...shown, ...(page?.payments ?? [])])
      setNext(page?.next ?? null)
      setStatus('idle')
    } catch (error) {
      failed(error)
    }
  }

  // Only searches what is loaded. "Vis eldre" brings in more.
  const needle = search.trim().toLowerCase().replace(/\s/g, '')
  const shown = needle
    ? entries.filter((entry) =>
        [entry.counterpartIban, entry.message ?? '', entry.amount.amount].some((text) =>
          text.toLowerCase().replace(/\s/g, '').includes(needle),
        ),
      )
    : entries
  const account = accounts.find((a) => a.iban === iban)

  if (chosen && account) return <Receipt entry={chosen} account={account} onClose={() => setChosen(null)} />

  return (
    <section>
      <h2>Betalinger</h2>
      <form className="payment" onSubmit={(e) => e.preventDefault()}>
        <label>
          Konto
          <select value={iban} onChange={(e) => setIban(e.target.value)}>
            {accounts.map((account) => (
              <option key={account.id} value={account.iban}>
                {account.name} ({account.iban})
              </option>
            ))}
          </select>
        </label>
        <label>
          Søk
          <input
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            placeholder="Kontonummer, melding eller beløp"
          />
        </label>
      </form>
      {shown.length > 0 && (
        <table className="stack">
          <thead>
            <tr>
              <th>Tidspunkt</th>
              <th>Fra / til</th>
              <th>Melding</th>
              <th className="amount">Beløp</th>
            </tr>
          </thead>
          <tbody>
            {shown.map((entry) => (
              <tr
                key={entry.id}
                className="clickable"
                tabIndex={0}
                title="Vis kvittering"
                onClick={() => setChosen(entry)}
                onKeyDown={(e) => e.key === 'Enter' && setChosen(entry)}
              >
                <td data-label="Tidspunkt">{when(entry.createdAt)}</td>
                <td data-label="Fra / til">
                  {entry.direction === 'IN' ? 'Fra ' : 'Til '}
                  <span className="iban">{entry.counterpartIban}</span>
                </td>
                <td data-label="Melding">{entry.message ?? ''}</td>
                <td data-label="Beløp" className={entry.direction === 'IN' ? 'amount ok' : 'amount'}>
                  {entry.direction === 'OUT' ? '-' : '+'}
                  {formatMoney(entry.amount)}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {status === 'idle' && entries.length === 0 && <p>Ingen betalinger på denne kontoen ennå.</p>}
      {status === 'idle' && entries.length > 0 && shown.length === 0 && <p>Ingen treff blant betalingene som er lastet.</p>}
      {shown.length > 0 && <p className="note">Trykk på en betaling for å se kvitteringen.</p>}
      {status === 'loading' && <p>Laster...</p>}
      {status === 'failed' && <p className="problem">Fikk ikke hentet betalingene. Prøv igjen.</p>}
      {status === 'idle' && next && (
        <p>
          <button type="button" onClick={older}>
            Vis eldre
          </button>
        </p>
      )}
    </section>
  )
}
