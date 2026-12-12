import { useState, type FormEvent } from 'react'
import { logInAgain, NotLoggedIn, setPaymentLimit, STEP_UP, type PaymentLimit } from './api'
import { saveDraft, takeDraft } from './drafts'
import { formatMoney } from './money'

const reasons: Record<string, string> = {
  above_bank_limit: 'Grensen kan ikke være høyere enn bankens grense.',
  invalid_request: 'Skriv et beløp, for eksempel 2000 eller 2000,50.',
  insufficient_scope: 'Innloggingen din gir ikke lov til å endre grensen. Logg ut og inn igjen.',
  rate_limited: 'For mange forsøk på kort tid. Vent et minutt og prøv igjen.',
}

const amountPattern = /^\d{1,9}([.,]\d{1,2})?$/
export const PENDING_LIMIT = 'nordicbank.pendingLimit'

type Status =
  | { kind: 'idle' }
  | { kind: 'sending' }
  | { kind: 'done'; text: string }
  | { kind: 'failed'; text: string }
  | { kind: 'stepUp' }

export function LimitForm({
  limit,
  onChanged,
  onLoggedOut,
}: {
  limit: PaymentLimit
  onChanged: (limit: PaymentLimit) => void
  onLoggedOut: () => void
}) {
  const [draft] = useState(() => takeDraft<string>(PENDING_LIMIT))
  const [amount, setAmount] = useState(draft ?? '')
  const [status, setStatus] = useState<Status>(
    draft ? { kind: 'done', text: 'Du har logget inn på nytt. Trykk Lagre for å heve grensen.' } : { kind: 'idle' },
  )

  const cleanAmount = amount.trim().replace(',', '.')
  const valid = amountPattern.test(cleanAmount)

  async function submit(event: FormEvent) {
    event.preventDefault()
    if (!valid || status.kind === 'sending') return
    setStatus({ kind: 'sending' })
    try {
      const result = await setPaymentLimit(cleanAmount)
      if (result.ok) {
        onChanged(result.limit)
        setAmount('')
        setStatus({ kind: 'done', text: 'Grensen er endret.' })
      } else if (result.error === STEP_UP) {
        setStatus({ kind: 'stepUp' })
      } else {
        setStatus({ kind: 'failed', text: reasons[result.error] ?? 'Grensen ble ikke endret.' })
      }
    } catch (error) {
      if (error instanceof NotLoggedIn) {
        onLoggedOut()
        return
      }
      setStatus({ kind: 'failed', text: 'Fikk ikke svar. Prøv igjen.' })
    }
  }

  function confirmWithLogin() {
    saveDraft(PENDING_LIMIT, amount)
    logInAgain()
  }

  return (
    <section>
      <h2>Grense for betalinger</h2>
      <p>
        Betalinger over <strong>{formatMoney(limit.limit)}</strong> må bekreftes med en ny innlogging. Du kan senke
        grensen når du vil. For å heve den må du logge inn på nytt. Den kan ikke være høyere enn bankens grense på{' '}
        {formatMoney(limit.bankLimit)}.
      </p>
      <form className="payment" onSubmit={submit}>
        <label>
          Ny grense
          <input
            value={amount}
            onChange={(e) => {
              setAmount(e.target.value)
              setStatus({ kind: 'idle' })
            }}
            inputMode="decimal"
          />
        </label>
        <button type="submit" disabled={!valid || status.kind === 'sending'}>
          Lagre
        </button>
      </form>
      {status.kind === 'sending' && <p>Lagrer...</p>}
      {status.kind === 'done' && <p className="ok">{status.text}</p>}
      {status.kind === 'failed' && <p className="problem">{status.text}</p>}
      {status.kind === 'stepUp' && (
        <div className="step-up">
          <p>For å heve grensen må du logge inn på nytt.</p>
          <button type="button" onClick={confirmWithLogin}>
            Logg inn på nytt
          </button>
        </div>
      )}
    </section>
  )
}
