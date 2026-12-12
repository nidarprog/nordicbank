import type { Money } from './api'

// Money that came in to one of the customer's accounts from someone else.
export type Incoming = { fromIban: string; toIban: string; amount: Money; at: string }

const RETRY_MS = 5000

// Follows /api/events while the page is open. It is read with fetch rather than EventSource, so the CSRF
// header goes along like on every other call. The portal ends the stream after a few minutes, and a new one
// is opened. It stops for good when the session is gone or [signal] is aborted.
export async function followIncoming(onIncoming: (incoming: Incoming) => void, signal: AbortSignal) {
  while (!signal.aborted) {
    let status = 0
    try {
      const response = await fetch('/api/events', {
        credentials: 'same-origin',
        headers: { 'X-CSRF': '1' },
        signal,
      })
      status = response.status
      if (response.ok && response.body) await readEvents(response.body, onIncoming)
    } catch {
      // Network gone or aborted. Tried again below unless aborted.
    }
    if (status === 401 || status === 403 || signal.aborted) return
    await new Promise((resolve) => setTimeout(resolve, status === 200 ? 0 : RETRY_MS))
  }
}

async function readEvents(body: ReadableStream<Uint8Array>, onIncoming: (incoming: Incoming) => void) {
  const reader = body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  for (;;) {
    const { done, value } = await reader.read()
    if (done) return
    buffer += decoder.decode(value, { stream: true })
    // An event ends with an empty line. Lines starting with ":" only keep the stream open.
    let end = buffer.indexOf('\n\n')
    while (end >= 0) {
      const data = buffer
        .slice(0, end)
        .split('\n')
        .find((line) => line.startsWith('data: '))
      if (data) onIncoming(JSON.parse(data.slice(6)) as Incoming)
      buffer = buffer.slice(end + 2)
      end = buffer.indexOf('\n\n')
    }
  }
}
