import type { Money } from './api'

// Formats "24250.75" as "24 250,75 NOK" from the string itself, without going through a float.
export function formatMoney(money: Money): string {
  const negative = money.amount.startsWith('-')
  const [whole, fraction = '00'] = money.amount.replace('-', '').split('.')
  const grouped = whole.replace(/\B(?=(\d{3})+(?!\d))/g, ' ')
  return `${negative ? '-' : ''}${grouped},${fraction.padEnd(2, '0')} ${money.currency}`
}

export function sameAmount(a: Money, b: Money | null): boolean {
  return b !== null && a.currency === b.currency && a.amount === b.amount
}

// Adds amounts in øre with BigInt, so no float rounding. Null if the list is empty or has more than one currency.
export function sum(list: Money[]): Money | null {
  if (list.length === 0 || list.some((money) => money.currency !== list[0].currency)) return null
  const total = list.reduce((acc, money) => acc + toMinor(money.amount), 0n)
  const negative = total < 0n
  const digits = (negative ? -total : total).toString().padStart(3, '0')
  const amount = `${negative ? '-' : ''}${digits.slice(0, -2)}.${digits.slice(-2)}`
  return { amount, currency: list[0].currency }
}

function toMinor(amount: string): bigint {
  const negative = amount.startsWith('-')
  const [whole, fraction = ''] = amount.replace('-', '').split('.')
  const minor = BigInt(whole) * 100n + BigInt(fraction.padEnd(2, '0').slice(0, 2))
  return negative ? -minor : minor
}
