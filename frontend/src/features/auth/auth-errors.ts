const defaultMessage = 'Sign-in failed. Please try again.'

const messages: Record<string, string> = {
  email_in_use: 'An account with this email already exists. Sign in with the method you used before.',
  not_registered: 'This account is not registered.',
  account_disabled: 'This account has been disabled.',
  no_verified_email: 'Your provider account has no verified email address.',
  identity_in_use: 'That sign-in method is already linked to another account.',
  rate_limited: 'Too many attempts. Try again shortly.',
  oauth_failed: defaultMessage,
}

export function authErrorMessage(code: string): string {
  return Object.hasOwn(messages, code) ? messages[code] : defaultMessage
}
