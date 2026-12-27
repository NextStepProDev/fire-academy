const ACCESS_TOKEN_KEY = 'p1_access_token'
const REFRESH_TOKEN_KEY = 'p1_refresh_token'
const EXPIRES_AT_KEY = 'p1_expires_at'

export interface AuthTokens {
  accessToken: string
  refreshToken: string
  expiresIn: number
}

export function saveTokens(tokens: AuthTokens): void {
  localStorage.setItem(ACCESS_TOKEN_KEY, tokens.accessToken)
  localStorage.setItem(REFRESH_TOKEN_KEY, tokens.refreshToken)
  const expiresAt = Date.now() + tokens.expiresIn * 1000
  localStorage.setItem(EXPIRES_AT_KEY, expiresAt.toString())
}

export function getAccessToken(): string | null {
  return localStorage.getItem(ACCESS_TOKEN_KEY)
}

export function getRefreshToken(): string | null {
  return localStorage.getItem(REFRESH_TOKEN_KEY)
}

export function isAccessTokenExpired(): boolean {
  const expiresAt = localStorage.getItem(EXPIRES_AT_KEY)
  if (!expiresAt) return true
  return Date.now() >= Number(expiresAt) - 30_000
}

export function clearTokens(): void {
  localStorage.removeItem(ACCESS_TOKEN_KEY)
  localStorage.removeItem(REFRESH_TOKEN_KEY)
  localStorage.removeItem(EXPIRES_AT_KEY)
}

export function hasTokens(): boolean {
  return getAccessToken() !== null && getRefreshToken() !== null
}

/**
 * Calls back when another tab removes the tokens. The browser sends `storage` only to the other tabs, and a
 * token rotation there is a new value rather than a removal, so it does not count. A null key means the
 * whole storage was cleared.
 */
export function onSessionEndedElsewhere(callback: () => void): () => void {
  const handler = (event: StorageEvent) => {
    if (event.storageArea !== localStorage) return
    if (event.key !== null && event.key !== REFRESH_TOKEN_KEY) return
    if (!hasTokens()) callback()
  }
  window.addEventListener('storage', handler)
  return () => window.removeEventListener('storage', handler)
}
