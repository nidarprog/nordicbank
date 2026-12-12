import { useCallback, useEffect, useState, type FormEvent } from 'react'
import {
  askForAccess,
  customerAccounts,
  customerPayments,
  endAccess,
  myAccess,
  NotLoggedIn,
  type Access,
  type CustomerAccount,
  type PaymentPage,
} from './api'
import { explain } from './App'

const statusText: Record<Access['status'], string> = {
  requested: 'Venter på kunden',
  granted: 'Godkjent',
  denied: 'Avslått',
  ended: 'Avsluttet',
  expired: 'Utløpt',
}

const time = (iso: string) => new Date(iso).toLocaleTimeString('nb-NO', { hour: '2-digit', minute: '2-digit' })

// Staff ask for access with the account number the customer gives them, and see nothing until the customer
// says yes in the bank. Then they can read for a while. Everything they open is logged and shown to the customer.
export function AccessList({ onLoggedOut }: { onLoggedOut: () => void }) {
  const [list, setList] = useState<Access[]>([])
  const [problem, setProblem] = useState<string | null>(null)
  const [open, setOpen] = useState<string | null>(null)

  const guard = useCallback(
    async <T,>(work: () => Promise<T>) => {
      try {
        return await work()
      } catch (error) {
        if (error instanceof NotLoggedIn) onLoggedOut()
        else setProblem(explain(''))
        return undefined
      }
    },
    [onLoggedOut],
  )

  const reload = useCallback(
    () =>
      guard(async () => {
        const answer = await myAccess()
        if (answer.ok) setList(answer.value)
        else setProblem(explain(answer.error))
      }),
    [guard],
  )

  useEffect(() => {
    reload()
    const timer = window.setInterval(reload, 10_000)
    return () => window.clearInterval(timer)
  }, [reload])

  return (
    <section>
      <h2>Be om tilgang</h2>
      <RequestForm
        onDone={(error) => {
          setProblem(error ? explain(error) : null)
          reload()
        }}
        guard={guard}
      />
      {problem && <p className="problem">{problem}</p>}
      <h2>Mine forespørsler</h2>
      {list.length === 0 ? (
        <p className="note">Ingen ennå.</p>
      ) : (
        <table>
          <thead>
            <tr>
              <th>Sak</th>
              <th>Begrunnelse</th>
              <th>Status</th>
              <th></th>
            </tr>
          </thead>
          <tbody>
            {list.map((access) => (
              <tr key={access.id}>
                <td>{access.caseRef}</td>
                <td>{access.reason}</td>
                <td className={`status-${access.status}`}>
                  {statusText[access.status]}
                  {access.status === 'requested' && ` (svar innen ${time(access.answerBy)})`}
                  {access.status === 'granted' && access.expiresAt && ` til ${time(access.expiresAt)}`}
                </td>
                <td className="actions">
                  {access.status === 'granted' && (
                    <button onClick={() => setOpen(open === access.id ? null : access.id)}>
                      {open === access.id ? 'Lukk' : 'Se kontoer'}
                    </button>
                  )}
                  {(access.status === 'granted' || access.status === 'requested') && (
                    <button
                      className="secondary"
                      onClick={() =>
                        guard(async () => {
                          await endAccess(access.id)
                          if (open === access.id) setOpen(null)
                          reload()
                        })
                      }
                    >
                      Avslutt
                    </button>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {open && <CustomerView access={open} guard={guard} />}
    </section>
  )
}

type Guard = <T>(work: () => Promise<T>) => Promise<T | undefined>

function RequestForm({ onDone, guard }: { onDone: (error: string | null) => void; guard: Guard }) {
  const [iban, setIban] = useState('')
  const [reason, setReason] = useState('')
  const [caseRef, setCaseRef] = useState('')
  const [busy, setBusy] = useState(false)

  const submit = (event: FormEvent) => {
    event.preventDefault()
    setBusy(true)
    guard(async () => {
      const answer = await askForAccess(iban.replace(/\s/g, ''), reason.trim(), caseRef.trim())
      // 409: an open request for this customer is already there, and it is in the list.
      if (answer.ok || answer.error === 'status_409') {
        setIban('')
        setReason('')
        setCaseRef('')
        onDone(null)
      } else {
        onDone(answer.error)
      }
    }).finally(() => setBusy(false))
  }

  return (
    <form className="request-form" onSubmit={submit}>
      <label>
        Kundens kontonummer
        <input value={iban} onChange={(e) => setIban(e.target.value)} required />
      </label>
      <label>
        Saksnummer
        <input value={caseRef} onChange={(e) => setCaseRef(e.target.value)} required />
      </label>
      <label>
        Begrunnelse (kunden ser denne)
        <input value={reason} onChange={(e) => setReason(e.target.value)} required minLength={10} maxLength={200} />
      </label>
      <button disabled={busy}>Send til kunden</button>
    </form>
  )
}

function CustomerView({ access, guard }: { access: string; guard: Guard }) {
  const [accounts, setAccounts] = useState<CustomerAccount[] | null>(null)
  const [problem, setProblem] = useState<string | null>(null)
  const [payments, setPayments] = useState<{ account: string; page: PaymentPage } | null>(null)

  useEffect(() => {
    guard(async () => {
      const answer = await customerAccounts(access)
      if (answer.ok) setAccounts(answer.value)
      else setProblem(explain(answer.error))
    })
  }, [access, guard])

  const showPayments = (account: string) =>
    guard(async () => {
      const answer = await customerPayments(access, account)
      if (answer.ok) setPayments({ account, page: answer.value })
      else setProblem(explain(answer.error))
    })

  if (problem) return <p className="problem">{problem}</p>
  if (!accounts) return <p>Laster ...</p>
  return (
    <section>
      <h2>Kundens kontoer</h2>
      <p className="note">Kontonumre er forkortet og meldinger er utelatt. Kunden ser at du har sett dette.</p>
      <table>
        <tbody>
          {accounts.map((account) => (
            <tr key={account.id} className="clickable" tabIndex={0} onClick={() => showPayments(account.id)}>
              <td>{account.name}</td>
              <td className="iban">{account.iban}</td>
              <td className="amount">
                {account.balance.amount} {account.balance.currency}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      {payments && (
        <table>
          <tbody>
            {payments.page.payments.map((payment) => (
              <tr key={payment.id}>
                <td>{new Date(payment.createdAt).toLocaleString('nb-NO')}</td>
                <td>{payment.direction === 'IN' ? 'Inn' : 'Ut'}</td>
                <td className="iban">{payment.counterpartIban}</td>
                <td className="amount">
                  {payment.amount.amount} {payment.amount.currency}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  )
}
