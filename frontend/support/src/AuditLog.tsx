import { useCallback, useEffect, useState } from 'react'
import { auditCheck, auditLog, NotLoggedIn, type AuditEntry } from './api'
import { explain } from './App'

// Supervision: the whole audit log, newest first, or only what is about one person. Click a person to see only
// them. Reading the log is logged too.
export function AuditLog({ onLoggedOut }: { onLoggedOut: () => void }) {
  const [person, setPerson] = useState('')
  const [entries, setEntries] = useState<AuditEntry[]>([])
  const [problem, setProblem] = useState<string | null>(null)
  const [chain, setChain] = useState<string | null>(null)

  const load = useCallback(
    async (who: string, before?: number) => {
      try {
        const answer = await auditLog(who, before)
        if (!answer.ok) return setProblem(explain(answer.error))
        setProblem(null)
        setEntries((old) => (before === undefined ? answer.value : [...old, ...answer.value]))
      } catch (error) {
        if (error instanceof NotLoggedIn) onLoggedOut()
        else setProblem(explain(''))
      }
    },
    [onLoggedOut],
  )

  useEffect(() => {
    load(person)
  }, [load, person])

  const check = async () => {
    const answer = await auditCheck()
    if (!answer.ok) return setProblem(explain(answer.error))
    const { status, entries: count, brokenAt } = answer.value
    setChain(status === 'OK' ? `Kjeden er hel (${count} hendelser).` : `Kjeden er brutt ved hendelse ${brokenAt}.`)
  }

  return (
    <section>
      <h2>Revisjonslogg</h2>
      <div className="actions">
        <button onClick={check}>Sjekk kjeden</button>
        {person && (
          <button className="secondary" onClick={() => setPerson('')}>
            Vis alle
          </button>
        )}
      </div>
      {chain && <p className={chain.includes('hel') ? 'ok' : 'problem'}>{chain}</p>}
      {problem && <p className="problem">{problem}</p>}
      {person && <p className="note">Bare hendelser om {person}.</p>}
      <table>
        <thead>
          <tr>
            <th>Tid</th>
            <th>Hvem</th>
            <th>Fra</th>
            <th>Hva</th>
            <th>Detaljer</th>
          </tr>
        </thead>
        <tbody>
          {entries.map((entry) => (
            <tr key={entry.id}>
              <td>{new Date(entry.at).toLocaleString('nb-NO')}</td>
              <td>
                <a href="#tilsyn" onClick={() => setPerson(entry.actor)}>
                  {entry.actor.slice(0, 8)}
                </a>
              </td>
              <td>{entry.client}</td>
              <td className={entry.outcome === 'done' ? '' : 'problem'}>{entry.action}</td>
              <td className="audit-details">
                {Object.entries(entry.details)
                  .map(([key, value]) => `${key}=${value}`)
                  .join(' ')}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      {entries.length > 0 && (
        <button className="secondary" onClick={() => load(person, entries[entries.length - 1].id)}>
          Eldre
        </button>
      )}
    </section>
  )
}
