import { describe, expect, it } from 'vitest'
import { authErrorMessage } from './auth-errors'

const fallback = 'Sign-in failed. Please try again.'

describe('authErrorMessage', () => {
  it.each(['email_in_use', 'not_registered', 'account_disabled', 'no_verified_email', 'identity_in_use', 'rate_limited'])(
    'has a specific message for %s', (code) => expect(authErrorMessage(code)).not.toBe(fallback))
  it('uses the default copy for oauth_failed and unknown codes', () => {
    expect(authErrorMessage('oauth_failed')).toBe(fallback)
    expect(authErrorMessage('whatever')).toBe(fallback)
  })
  it('explains an existing account', () => {
    expect(authErrorMessage('email_in_use')).toBe('An account with this email already exists. Sign in with the method you used before.')
  })
})
