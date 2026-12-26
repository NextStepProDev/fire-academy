/**
 * Remembers that THIS tab set off for Google, so the callback page can tell a sign-in the visitor
 * started from a link somebody sent them. Without it, a link carrying the sender's own tokens would
 * quietly sign the visitor in to the sender's account, and whatever they typed next would land there.
 */
const KEY = 'fa_google_sign_in_started'
const VALID_FOR_MS = 10 * 60 * 1000

export function markGoogleSignInStarted(): void {
  try {
    sessionStorage.setItem(KEY, String(Date.now()))
  } catch {
    // Storage blocked: the callback will send the visitor back to the sign-in page.
  }
}

/** True once per started sign-in; the mark is removed on the first read. */
export function consumeGoogleSignInStarted(): boolean {
  try {
    const startedAt = Number(sessionStorage.getItem(KEY))
    sessionStorage.removeItem(KEY)
    return startedAt > 0 && Date.now() - startedAt < VALID_FOR_MS
  } catch {
    return false
  }
}
