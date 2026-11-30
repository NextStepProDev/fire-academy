import type { QueryClient } from '@tanstack/react-query'

/**
 * Everything that shows an enrollment, refreshed after one is added or removed — from either screen.
 *
 * The user's card and the event panel each refreshed only themselves: enrolling someone from the card
 * left the event lists and their participant counts stale, and enrolling from the event left the card
 * stale, for up to the global five-minute staleTime. One list, called by both, so they cannot drift again.
 *
 * Without an `eventId` (the card removes an enrollment it knows only by id) every event's participant
 * list is refreshed; without a `userId` every user card is.
 */
export function invalidateEnrollmentChange(
  queryClient: QueryClient,
  { eventId, userId }: { eventId?: string; userId?: string },
): void {
  queryClient.invalidateQueries({ queryKey: eventId ? ['admin', 'enrollments', eventId] : ['admin', 'enrollments'] })
  queryClient.invalidateQueries({ queryKey: ['admin', 'events'] })
  queryClient.invalidateQueries({ queryKey: ['public', 'events'] })
  queryClient.invalidateQueries({ queryKey: userId ? ['admin-user', userId] : ['admin-user'] })
}
