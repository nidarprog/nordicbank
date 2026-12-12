import { useEffect, useState } from 'react'
import { answerSupport, logInAgain, NotLoggedIn, STEP_UP, supportRequests, type SupportRequest } from './api'

const time = (at: string) => new Date(at).toLocaleTimeString('nb-NO', { timeStyle: 'short' })

// Looks for new requests this often while the customer is logged in.
const POLL_MS = 10000

// Customer support can't see anything until the customer says yes here. A request waits for ten minutes, a yes
// lasts for thirty, and the customer can end it before that. Saying yes needs a recent login, so the page may send
// the customer through the login first; the request is still waiting when they come back.
export function SupportRequests({ onLoggedOut }: { onLoggedOut: () => void }) {
  const [requests, setRequests] = useState<SupportRequest[]>([])
  const [problem, setProblem] = useState<string | null>(null)

  async function load() {
    try {
      setRequests((await supportRequests()) ?? [])
    } catch (error) {
      if (error instanceof NotLoggedIn) onLoggedOut()
    }
  }

  useEffect(() => {
    void load()
    const timer = setInterval(() => void load(), POLL_MS)
    return () => clearInterval(timer)
  }, [])

  async function answer(request: SupportRequest, what: 'grant' | 'deny' | 'end') {
    setProblem(null)
    try {
      const result = await answerSupport(request.id, what)
      if (!result.ok && result.error === STEP_UP) {
        logInAgain()
        return
      }
      if (!result.ok) setProblem('Det gikk ikke. Forespørselen kan ha gått ut på tid.')
      await load()
    } catch (error) {
      if (error instanceof NotLoggedIn) onLoggedOut()
      else setProblem('Det gikk ikke. Prøv igjen.')
    }
  }

  const open = requests.filter((request) => request.status === 'requested' || request.status === 'granted')
  if (open.length === 0) return null

  return (
    <div className="support no-print" role="alert">
      {open.map((request) => (
        <div className="support-request" key={request.id}>
          {request.status === 'requested' ? (
            <p>
              <strong>{request.staffName}</strong> i kundestøtte ber om å se kontoene og betalingene dine i 30 minutter.
              Grunn: {request.reason} (sak {request.caseRef}). Svar innen {time(request.answerBy)}.
            </p>
          ) : (
            <p>
              <strong>{request.staffName}</strong> i kundestøtte kan se kontoene og betalingene dine til{' '}
              {request.expiresAt && time(request.expiresAt)}. Kontonumre vises bare med de fire siste sifrene, og
              meldinger på betalinger vises ikke.
            </p>
          )}
          <div className="actions">
            {request.status === 'requested' && (
              <>
                <button onClick={() => answer(request, 'grant')}>Godta</button>
                <button className="secondary" onClick={() => answer(request, 'deny')}>
                  Avslå
                </button>
              </>
            )}
            {request.status === 'granted' && (
              <button className="secondary" onClick={() => answer(request, 'end')}>
                Avslutt tilgangen nå
              </button>
            )}
          </div>
        </div>
      ))}
      {problem && <p className="problem">{problem}</p>}
      <p className="note">Kundestøtte kan bare lese, ikke betale eller endre noe. Alt de ser står under Aktivitet.</p>
    </div>
  )
}
