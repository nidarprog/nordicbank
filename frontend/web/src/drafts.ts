// What the customer had typed, kept while they log in again. Only in this tab, and removed when read.

export function saveDraft(key: string, value: unknown) {
  sessionStorage.setItem(key, JSON.stringify(value))
}

export function takeDraft<T>(key: string): T | null {
  const saved = sessionStorage.getItem(key)
  sessionStorage.removeItem(key)
  try {
    return saved ? (JSON.parse(saved) as T) : null
  } catch {
    return null
  }
}

// Whether a draft is waiting, without taking it. The page uses it to open the right tab after a new login.
export function hasDraft(key: string): boolean {
  return sessionStorage.getItem(key) !== null
}
