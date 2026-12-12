import type { Account, HistoryEntry } from './api'
import { formatMoney } from './money'

const when = (createdAt: string) =>
  new Date(createdAt).toLocaleString('nb-NO', { dateStyle: 'long', timeStyle: 'medium' })

// One payment, as the chosen account saw it. Print gives a page with only this on it, see styles.css.
export function Receipt({ entry, account, onClose }: { entry: HistoryEntry; account: Account; onClose: () => void }) {
  const incoming = entry.direction === 'IN'
  const ours = `${account.name} (${account.iban})`
  return (
    <section className="receipt">
      <h2>Kvittering</h2>
      <dl>
        <dt>Type</dt>
        <dd>{incoming ? 'Innbetaling' : 'Utbetaling'}</dd>
        <dt>Fra</dt>
        <dd className="iban">{incoming ? entry.counterpartIban : ours}</dd>
        <dt>Til</dt>
        <dd className="iban">{incoming ? ours : entry.counterpartIban}</dd>
        <dt>Beløp</dt>
        <dd className="amount-big">{formatMoney(entry.amount)}</dd>
        <dt>Melding</dt>
        <dd>{entry.message ?? '-'}</dd>
        <dt>Tidspunkt</dt>
        <dd>{when(entry.createdAt)}</dd>
        <dt>Referanse</dt>
        <dd className="iban">{entry.id}</dd>
      </dl>
      <div className="actions no-print">
        <button type="button" onClick={() => window.print()}>
          Skriv ut
        </button>
        <button type="button" className="secondary" onClick={onClose}>
          Tilbake
        </button>
      </div>
    </section>
  )
}
