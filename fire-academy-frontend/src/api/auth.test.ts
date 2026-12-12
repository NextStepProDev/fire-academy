import { describe, it, expect, afterEach, vi } from 'vitest'
import { loginUser } from './auth'
import { fixOrphans } from '../utils/typography'

/**
 * A 403 the application did not write (no message: CORS, a proxy, a firewall) stops the login before
 * the password is read. Found in Mocny Grzbiet's manual testing (02.12.2026): logging in from a phone
 * on the dev server showed "Błąd autoryzacji (403)", which reads like a wrong password.
 */
describe('login refused in front of the application', () => {
  afterEach(() => vi.restoreAllMocks())

  it('says the server refused the connection when the 403 carries no message', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response('Invalid CORS request', { status: 403 }))

    const error = await loginUser({ email: 'anna@test.com', password: 'x' }).catch(e => e)

    expect(error.status).toBe(403)
    // Translations come out with Polish typography (no-break space after one-letter words).
    expect(error.message).toBe(fixOrphans('Serwer odrzucił połączenie. Odśwież stronę i spróbuj ponownie — jeśli problem się powtórzy, skontaktuj się z nami.'))
  })

  it('keeps the message the application gave its own 403', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response(
      JSON.stringify({ message: 'Konto jest zablokowane' }),
      { status: 403, headers: { 'Content-Type': 'application/json' } },
    ))

    await expect(loginUser({ email: 'anna@test.com', password: 'x' })).rejects.toThrow('Konto jest zablokowane')
  })
})
