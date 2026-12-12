import { useEffect, useState, type FormEvent } from 'react'
import { logInAgain, NotLoggedIn, pay, payees, STEP_UP, type Account, type Money, type Payee } from './api'
import { saveDraft, takeDraft } from './drafts'
import { formatMoney } from './money'

const reasons: Record<string, string> = {
  insufficient_funds: 'Det er ikke nok penger på kontoen.',
  unknown_creditor_account: 'Fant ingen konto i banken med det kontonummeret.',
  same_account: 'Du kan ikke betale til samme konto.',
  currency_mismatch: 'Kontoene har ulik valuta.',
  account_not_found: 'Fant ikke kontoen du vil betale fra.',
  idempotency_key_reused: 'Betalingen ble endret underveis. Prøv igjen.',
  invalid_request: 'Sjekk feltene og prøv igjen.',
  insufficient_scope: 'Innloggingen din gir ikke lov til å betale. Logg ut og inn igjen.',
  rate_limited: 'For mange forsøk på kort tid. Vent et minutt og prøv igjen.',
}

const amountPattern = /^\d{1,9}([.,]\d{1,2})?$/

// A transfer is a payment between two of the customer's own accounts. Same call, same limit, same step-up.
export type Mode = 'payment' | 'transfer'

export const PENDING: Record<Mode, string> = {
  payment: 'nordicbank.pendingPayment',
  transfer: 'nordicbank.pendingTransfer',
}
type Draft = { fromIban: string; toIban: string; amount: string; message: string }

type Status =
  | { kind: 'idle' }
  | { kind: 'sending' }
  | { kind: 'done'; text: string }
  | { kind: 'failed'; text: string; canRetry: boolean }
  | { kind: 'stepUp' }

export function PaymentForm({
  mode,
  accounts,
  limit,
  onPaid,
  onLoggedOut,
}: {
  mode: Mode
  accounts: Account[]
  limit: Money
  onPaid: () => void
  onLoggedOut: () => void
}) {
  const transfer = mode === 'transfer'
  const [draft] = useState(() => takeDraft<Draft>(PENDING[mode]))
  const [fromIban, setFromIban] = useState(draft?.fromIban ?? accounts[0]?.iban ?? '')
  const [toIban, setToIban] = useState(draft?.toIban ?? (transfer ? (accounts[1]?.iban ?? '') : ''))
  const [amount, setAmount] = useState(draft?.amount ?? '')
  const [message, setMessage] = useState(draft?.message ?? '')
  const [status, setStatus] = useState<Status>(
    draft
      ? { kind: 'done', text: `Du har logget inn på nytt. Sjekk feltene og trykk ${transfer ? 'Overfør' : 'Betal'}.` }
      : { kind: 'idle' },
  )
  const [saved, setSaved] = useState<Payee[]>([])

  // Saved payees to pick from. Without them the form works as before, so a failure here only hides the list.
  useEffect(() => {
    if (transfer) return
    payees()
      .then((list) => setSaved(list ?? []))
      .catch(() => setSaved([]))
  }, [transfer])

  // One key per payment. A new one is made when the form changes or a payment goes through.
  const [key, setKey] = useState(() => crypto.randomUUID())

  function change(setter: (value: string) => void) {
    return (value: string) => {
      setter(value)
      setKey(crypto.randomUUID())
      setStatus({ kind: 'idle' })
    }
  }

  const from = accounts.find((account) => account.iban === fromIban)
  const others = accounts.filter((account) => account.iban !== fromIban)

  function chooseFrom(iban: string) {
    change(setFromIban)(iban)
    // The same account on both sides is never a transfer. Move "to" to the first other account.
    if (transfer && iban === toIban) setToIban(accounts.find((account) => account.iban !== iban)?.iban ?? '')
  }
  const cleanAmount = amount.trim().replace(',', '.')
  const valid =
    from !== undefined &&
    toIban.trim().length > 0 &&
    (!transfer || toIban !== fromIban) &&
    amountPattern.test(cleanAmount)

  async function submit(event: FormEvent) {
    event.preventDefault()
    if (!valid || status.kind === 'sending') return
    setStatus({ kind: 'sending' })
    try {
      const result = await pay(
        {
          fromIban,
          toIban: toIban.replace(/\s/g, '').toUpperCase(),
          amount: cleanAmount,
          currency: from.balance.currency,
          message: message.trim() || undefined,
        },
        key,
      )
      if (result.ok) {
        const what = transfer ? 'Overføringen' : 'Betalingen'
        setStatus({ kind: 'done', text: result.replayed ? `${what} var allerede sendt.` : `${what} er gjort.` })
        if (!transfer) setToIban('')
        setAmount('')
        setMessage('')
        setKey(crypto.randomUUID())
        onPaid()
      } else if (result.error === STEP_UP) {
        setStatus({ kind: 'stepUp' })
      } else {
        const text = reasons[result.error] ?? `${transfer ? 'Overføringen' : 'Betalingen'} gikk ikke gjennom.`
        setStatus({ kind: 'failed', text, canRetry: false })
      }
    } catch (error) {
      if (error instanceof NotLoggedIn) {
        onLoggedOut()
        return
      }
      // Network error: we don't know if it went through. Trying again with the same key is safe.
      setStatus({ kind: 'failed', text: 'Fikk ikke svar. Du kan trygt prøve igjen.', canRetry: true })
    }
  }

  function confirmWithLogin() {
    const saved: Draft = { fromIban, toIban, amount, message }
    saveDraft(PENDING[mode], saved)
    logInAgain()
  }

  return (
    <section>
      <h2>{transfer ? 'Overføring mellom egne kontoer' : 'Ny betaling'}</h2>
      {transfer && accounts.length < 2 && <p>Du trenger minst to kontoer for å overføre mellom dem.</p>}
      <form className="payment" onSubmit={submit}>
        <label>
          Fra konto
          <select value={fromIban} onChange={(e) => chooseFrom(e.target.value)}>
            {accounts.map((account) => (
              <option key={account.id} value={account.iban}>
                {account.name} ({account.iban})
              </option>
            ))}
          </select>
        </label>
        {transfer ? (
          <label>
            Til konto
            <select value={toIban} onChange={(e) => change(setToIban)(e.target.value)}>
              {others.map((account) => (
                <option key={account.id} value={account.iban}>
                  {account.name} ({formatMoney(account.balance)})
                </option>
              ))}
            </select>
          </label>
        ) : (
          <>
            {saved.length > 0 && (
              <label>
                Lagret mottaker
                <select
                  value={saved.find((payee) => payee.iban === toIban.replace(/\s/g, '').toUpperCase())?.iban ?? ''}
                  onChange={(e) => change(setToIban)(e.target.value)}
                >
                  <option value="">Velg mottaker</option>
                  {saved.map((payee) => (
                    <option key={payee.id} value={payee.iban}>
                      {payee.name} ({payee.iban})
                    </option>
                  ))}
                </select>
              </label>
            )}
            <label>
              Til kontonummer
              <input value={toIban} onChange={(e) => change(setToIban)(e.target.value)} placeholder="NO03..." />
            </label>
          </>
        )}
        <label>
          Beløp
          <input value={amount} onChange={(e) => change(setAmount)(e.target.value)} inputMode="decimal" />
        </label>
        <label>
          Melding
          <input value={message} onChange={(e) => change(setMessage)(e.target.value)} maxLength={140} />
        </label>
        <button type="submit" disabled={!valid || status.kind === 'sending'}>
          {status.kind === 'failed' && status.canRetry ? 'Prøv igjen' : transfer ? 'Overfør' : 'Betal'}
        </button>
      </form>
      {status.kind === 'sending' && <p>Sender...</p>}
      {status.kind === 'done' && <p className="ok">{status.text}</p>}
      {status.kind === 'failed' && <p className="problem">{status.text}</p>}
      {status.kind === 'stepUp' && (
        <div className="step-up">
          <p>
            {transfer ? 'Overføringer' : 'Betalinger'} over {formatMoney(limit)} må bekreftes med en ny innlogging.
          </p>
          <button type="button" onClick={confirmWithLogin}>
            Bekreft med ny innlogging
          </button>
        </div>
      )}
    </section>
  )
}
