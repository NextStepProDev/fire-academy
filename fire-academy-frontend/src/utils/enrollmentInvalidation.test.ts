import { describe, it, expect } from 'vitest'
import { QueryClient } from '@tanstack/react-query'
import { invalidateEnrollmentChange } from './enrollmentInvalidation'

function seeded() {
  const queryClient = new QueryClient()
  for (const key of [
    ['admin', 'enrollments', 'ev-1'],
    ['admin', 'enrollments', 'ev-2'],
    ['admin', 'events', 'TRAINING'],
    ['public', 'events'],
    ['admin-user', 'u-1'],
    ['admin-user', 'u-2'],
  ]) {
    queryClient.setQueryData(key, {})
  }
  return queryClient
}

const stale = (qc: QueryClient, key: string[]) => qc.getQueryState(key)?.isInvalidated

describe('invalidateEnrollmentChange', () => {
  it('refreshes the event lists, counts and the card when the card enrolls someone', () => {
    const qc = seeded()
    invalidateEnrollmentChange(qc, { userId: 'u-1' })

    expect(stale(qc, ['admin', 'events', 'TRAINING'])).toBe(true)
    expect(stale(qc, ['public', 'events'])).toBe(true)
    expect(stale(qc, ['admin', 'enrollments', 'ev-1'])).toBe(true)
    expect(stale(qc, ['admin-user', 'u-1'])).toBe(true)
    expect(stale(qc, ['admin-user', 'u-2'])).toBe(false)
  })

  it('refreshes the user cards when the event panel enrolls someone', () => {
    const qc = seeded()
    invalidateEnrollmentChange(qc, { eventId: 'ev-1' })

    expect(stale(qc, ['admin', 'enrollments', 'ev-1'])).toBe(true)
    expect(stale(qc, ['admin', 'enrollments', 'ev-2'])).toBe(false)
    expect(stale(qc, ['admin-user', 'u-1'])).toBe(true)
  })
})
