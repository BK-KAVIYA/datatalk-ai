import { zodResolver } from '@hookform/resolvers/zod'
import { useQuery } from '@tanstack/react-query'
import { Database, KeyRound, LockKeyhole, MailCheck, ShieldCheck, Sparkles, UserPlus } from 'lucide-react'
import { useEffect, useRef, useState, type ReactNode } from 'react'
import { useForm } from 'react-hook-form'
import { Link, Navigate, Route, Routes, useNavigate, useSearchParams } from 'react-router-dom'
import { z } from 'zod'
import { Brand, Failure, Loading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { api, ApiError, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import type { AuthProviders, Session } from '@/types/api'

const passwordRule = z.string()
  .min(12, 'Use at least 12 characters.')
  .refine((value) => new TextEncoder().encode(value).length <= 72, 'Use at most 72 UTF-8 bytes.')
const email = z.email('Enter a valid email address.')

const googleErrors: Record<string, string> = {
  google_failed: 'Google sign-in could not be completed. Try again.',
  google_cancelled: 'Google sign-in was cancelled.',
  google_unverified: 'Your Google account email address is not verified.',
  registration_disabled: 'Sign-up is turned off on this instance. Ask your administrator for an account.',
}

function useProviders() {
  return useQuery({ queryKey: ['auth-providers'], queryFn: () => api<AuthProviders>('/auth/providers', undefined, false), retry: false })
}

/** Public routes shown when nobody is signed in. */
export default function AuthPage() {
  const providers = useProviders()
  if (providers.isPending) return <Shell><Loading label="Checking workspace…" /></Shell>
  if (providers.isError) return <Shell><Failure error={providers.error} /></Shell>
  const options = providers.data
  if (options.setupRequired) return <Shell><SetupForm /></Shell>
  return <Routes>
    <Route path="/login" element={<Shell><LoginForm options={options} /></Shell>} />
    <Route path="/register" element={<Shell>{options.registration ? <RegisterForm options={options} /> : <Navigate to="/login" replace />}</Shell>} />
    <Route path="/forgot-password" element={<Shell><ForgotPasswordForm options={options} /></Shell>} />
    <Route path="/reset-password" element={<Shell><ResetPasswordForm /></Shell>} />
    <Route path="/verify-email" element={<Shell><VerifyEmail /></Shell>} />
    <Route path="*" element={<Navigate to="/login" replace />} />
  </Routes>
}

function Shell({ children }: { children: ReactNode }) {
  return <main className="auth-shell">
    <aside className="auth-brand-panel">
      <Brand />
      <div className="auth-message">
        <span className="auth-insight-icon"><Sparkles aria-hidden /></span>
        <h1>Talk to your database.<br />Stay in control of your data.</h1>
        <p>Ask questions in plain language, see the exact read-only query behind every answer, and decide what the AI may access.</p>
      </div>
      <span className="auth-footer"><Database size={17} aria-hidden /> Read-only analytics for MySQL and MongoDB</span>
    </aside>
    <section className="auth-content"><div className="auth-form">{children}</div></section>
  </main>
}

function Heading({ icon, title, text }: { icon: ReactNode; title: string; text: string }) {
  return <>
    <span className="feature-icon">{icon}</span>
    <h2>{title}</h2>
    <p>{text}</p>
  </>
}

function GoogleButton({ remember, label }: { remember: boolean; label: string }) {
  return <>
    <Button asChild variant="outline" className="google-button"><a href={'/api/v1/auth/google/start?remember=' + remember}>
      <svg width="18" height="18" viewBox="0 0 48 48" aria-hidden><path fill="#FFC107" d="M43.6 20.5H42V20H24v8h11.3C33.7 32.7 29.2 36 24 36c-6.6 0-12-5.4-12-12s5.4-12 12-12c3.1 0 5.8 1.2 7.9 3.1l5.7-5.7C34 6.1 29.3 4 24 4 12.9 4 4 12.9 4 24s8.9 20 20 20 20-8.9 20-20c0-1.3-.1-2.4-.4-3.5z" /><path fill="#FF3D00" d="m6.3 14.7 6.6 4.8C14.7 15.1 19 12 24 12c3.1 0 5.8 1.2 7.9 3.1l5.7-5.7C34 6.1 29.3 4 24 4 16.3 4 9.7 8.3 6.3 14.7z" /><path fill="#4CAF50" d="M24 44c5.2 0 9.9-2 13.4-5.2l-6.2-5.2c-2 1.5-4.5 2.4-7.2 2.4-5.2 0-9.6-3.3-11.3-8l-6.5 5C9.5 39.6 16.2 44 24 44z" /><path fill="#1976D2" d="M43.6 20.5H42V20H24v8h11.3c-.8 2.2-2.2 4.2-4.1 5.6l6.2 5.2C37 39.2 44 34 44 24c0-1.3-.1-2.4-.4-3.5z" /></svg>
      {label}
    </a></Button>
    <div className="auth-divider"><span>or</span></div>
  </>
}

function useStartSession() {
  const setSession = useWorkspace((state) => state.setSession)
  const navigate = useNavigate()
  return (session: Session) => {
    navigate('/', { replace: true })
    setSession(session)
  }
}

const loginFields = z.object({ email, password: z.string().min(1, 'Enter your password.'), rememberMe: z.boolean() })

function LoginForm({ options }: { options: AuthProviders }) {
  const startSession = useStartSession()
  const [params] = useSearchParams()
  const [error, setError] = useState<unknown>(params.get('error') ? new Error(googleErrors[params.get('error')!] ?? googleErrors.google_failed) : null)
  const [resent, setResent] = useState(false)
  const { register, handleSubmit, watch, getValues, formState: { errors, isSubmitting } } = useForm<z.infer<typeof loginFields>>({
    resolver: zodResolver(loginFields), defaultValues: { email: '', password: '', rememberMe: false },
  })
  const unverified = error instanceof ApiError && error.code === 'EMAIL_NOT_VERIFIED'

  async function submit(values: z.infer<typeof loginFields>) {
    setError(null)
    setResent(false)
    try {
      startSession(await api<Session>('/auth/login', json('POST', values), false))
    } catch (exception) {
      setError(exception)
    }
  }

  async function resend() {
    await api('/auth/verification/resend', json('POST', { email: getValues('email') }), false).catch(() => undefined)
    setResent(true)
  }

  return <>
    <Heading icon={<LockKeyhole size={22} aria-hidden />} title="Sign in" text="Open your DataTalk AI workspace." />
    {options.google && <GoogleButton remember={watch('rememberMe')} label="Continue with Google" />}
    {error != null && <Failure error={error} />}
    {unverified && (resent
      ? <p className="success-message" role="status">If the account still needs verification, a new link is on its way.</p>
      : <Button variant="outline" onClick={() => void resend()}><MailCheck size={16} />Send a new verification link</Button>)}
    <form onSubmit={handleSubmit(submit)} noValidate>
      <label>Email<input type="email" autoComplete="username" {...register('email')} />{errors.email && <small className="field-error">{errors.email.message}</small>}</label>
      <label>Password<input type="password" autoComplete="current-password" {...register('password')} />{errors.password && <small className="field-error">{errors.password.message}</small>}</label>
      <div className="auth-row">
        <label className="checkbox-label"><input type="checkbox" {...register('rememberMe')} />Remember me for 30 days</label>
        {options.passwordReset && <Link to="/forgot-password">Forgot password?</Link>}
      </div>
      <Button type="submit" disabled={isSubmitting}>{isSubmitting ? 'Signing in…' : 'Sign in'}</Button>
    </form>
    {options.registration && <p className="auth-switch">New to DataTalk AI? <Link to="/register">Create an account</Link></p>}
  </>
}

const registerFields = z.object({
  displayName: z.string().trim().min(1, 'Enter your name.').max(120),
  email,
  password: passwordRule,
  rememberMe: z.boolean(),
})

function RegisterForm({ options }: { options: AuthProviders }) {
  const startSession = useStartSession()
  const [error, setError] = useState<unknown>(null)
  const [sentTo, setSentTo] = useState<string | null>(null)
  const { register, handleSubmit, watch, formState: { errors, isSubmitting } } = useForm<z.infer<typeof registerFields>>({
    resolver: zodResolver(registerFields), defaultValues: { displayName: '', email: '', password: '', rememberMe: false },
  })

  async function submit(values: z.infer<typeof registerFields>) {
    setError(null)
    try {
      const result = await api<Session | { verificationRequired: true }>('/auth/register', json('POST', values), false)
      if ('accessToken' in result) startSession(result)
      else setSentTo(values.email)
    } catch (exception) {
      setError(exception)
    }
  }

  if (sentTo) return <>
    <Heading icon={<MailCheck size={22} aria-hidden />} title="Check your email" text={`We sent a verification link to ${sentTo}. Open it within 24 hours to finish creating your account.`} />
    <p className="auth-switch">Already verified? <Link to="/login">Sign in</Link></p>
  </>

  return <>
    <Heading icon={<UserPlus size={22} aria-hidden />} title="Create your account" text="You get a private personal workspace. Try the demo data or connect your own database with read-only access." />
    {options.google && <GoogleButton remember={watch('rememberMe')} label="Sign up with Google" />}
    {error != null && <Failure error={error} />}
    <form onSubmit={handleSubmit(submit)} noValidate>
      <label>Name<input autoComplete="name" {...register('displayName')} />{errors.displayName && <small className="field-error">{errors.displayName.message}</small>}</label>
      <label>Email<input type="email" autoComplete="email" {...register('email')} />{errors.email && <small className="field-error">{errors.email.message}</small>}</label>
      <label>Password<input type="password" autoComplete="new-password" {...register('password')} aria-describedby="password-hint" />
        {errors.password ? <small className="field-error">{errors.password.message}</small> : <small id="password-hint" className="muted">At least 12 characters. A passphrase works well.</small>}</label>
      <label className="checkbox-label"><input type="checkbox" {...register('rememberMe')} />Remember me for 30 days</label>
      <Button type="submit" disabled={isSubmitting}>{isSubmitting ? 'Creating account…' : 'Create account'}</Button>
    </form>
    <p className="auth-switch">Already have an account? <Link to="/login">Sign in</Link></p>
  </>
}

function ForgotPasswordForm({ options }: { options: AuthProviders }) {
  const [error, setError] = useState<unknown>(null)
  const [sent, setSent] = useState(false)
  const { register, handleSubmit, formState: { errors, isSubmitting } } = useForm<{ email: string }>({
    resolver: zodResolver(z.object({ email })), defaultValues: { email: '' },
  })
  async function submit(values: { email: string }) {
    setError(null)
    try {
      await api('/auth/password/forgot', json('POST', values), false)
      setSent(true)
    } catch (exception) {
      setError(exception)
    }
  }
  return <>
    <Heading icon={<KeyRound size={22} aria-hidden />} title="Reset your password" text={options.passwordReset
      ? 'Enter your account email. If an account exists, we send a link that is valid for one hour.'
      : 'Password reset by email is not configured on this instance. Ask your administrator to reset your password.'} />
    {sent ? <p className="success-message" role="status">If an account exists for that address, a reset link is on its way.</p>
      : options.passwordReset && <>
        {error != null && <Failure error={error} />}
        <form onSubmit={handleSubmit(submit)} noValidate>
          <label>Email<input type="email" autoComplete="email" {...register('email')} />{errors.email && <small className="field-error">{errors.email.message}</small>}</label>
          <Button type="submit" disabled={isSubmitting}>{isSubmitting ? 'Sending…' : 'Send reset link'}</Button>
        </form>
      </>}
    <p className="auth-switch"><Link to="/login">Back to sign in</Link></p>
  </>
}

const resetFields = z.object({ password: passwordRule, confirm: z.string() })
  .refine((values) => values.password === values.confirm, { message: 'The passwords do not match.', path: ['confirm'] })

function ResetPasswordForm() {
  const [params] = useSearchParams()
  const token = params.get('token') ?? ''
  const [error, setError] = useState<unknown>(null)
  const [done, setDone] = useState(false)
  const { register, handleSubmit, formState: { errors, isSubmitting } } = useForm<z.infer<typeof resetFields>>({
    resolver: zodResolver(resetFields), defaultValues: { password: '', confirm: '' },
  })
  async function submit(values: z.infer<typeof resetFields>) {
    setError(null)
    try {
      await api('/auth/password/reset', json('POST', { token, password: values.password }), false)
      setDone(true)
    } catch (exception) {
      setError(exception)
    }
  }
  if (done) return <>
    <Heading icon={<ShieldCheck size={22} aria-hidden />} title="Password changed" text="Your password was updated and every other session was signed out." />
    <Button asChild><Link to="/login">Sign in</Link></Button>
  </>
  return <>
    <Heading icon={<KeyRound size={22} aria-hidden />} title="Choose a new password" text="The new password replaces the old one and signs out all existing sessions." />
    {!token && <Failure error={new Error('This reset link is incomplete. Request a new one.')} />}
    {error != null && <Failure error={error} />}
    <form onSubmit={handleSubmit(submit)} noValidate>
      <label>New password<input type="password" autoComplete="new-password" {...register('password')} />{errors.password && <small className="field-error">{errors.password.message}</small>}</label>
      <label>Confirm new password<input type="password" autoComplete="new-password" {...register('confirm')} />{errors.confirm && <small className="field-error">{errors.confirm.message}</small>}</label>
      <Button type="submit" disabled={isSubmitting || !token}>{isSubmitting ? 'Saving…' : 'Change password'}</Button>
    </form>
    <p className="auth-switch"><Link to="/forgot-password">Request a new link</Link></p>
  </>
}

function VerifyEmail() {
  const [params] = useSearchParams()
  const startSession = useStartSession()
  const [error, setError] = useState<unknown>(null)
  const started = useRef(false)
  const token = params.get('token') ?? ''
  useEffect(() => {
    // Tokens are single-use, so guard against React's double effect invocation in development.
    if (started.current || !token) return
    started.current = true
    api<Session>('/auth/verify-email', json('POST', { token }), false).then(startSession, setError)
  }, [token, startSession])
  return <>
    <Heading icon={<MailCheck size={22} aria-hidden />} title="Verifying your email" text="One moment while we confirm your address." />
    {!token ? <Failure error={new Error('This verification link is incomplete.')} /> : error != null ? <>
      <Failure error={error} />
      <p className="auth-switch">Sign in to request a new verification link. <Link to="/login">Sign in</Link></p>
    </> : <Loading label="Verifying…" />}
  </>
}

const setupFields = z.object({
  displayName: z.string().trim().min(1, 'Enter a display name.').max(120),
  email,
  password: passwordRule,
  setupToken: z.string().min(1, 'Enter the administrator setup token.'),
})

function SetupForm() {
  const startSession = useStartSession()
  const [error, setError] = useState<unknown>(null)
  const { register, handleSubmit, formState: { errors, isSubmitting } } = useForm<z.infer<typeof setupFields>>({
    resolver: zodResolver(setupFields), defaultValues: { displayName: '', email: '', password: '', setupToken: '' },
  })
  async function submit(values: z.infer<typeof setupFields>) {
    setError(null)
    try {
      startSession(await api<Session>('/auth/setup', json('POST', values), false))
    } catch (exception) {
      setError(exception)
    }
  }
  return <>
    <Heading icon={<ShieldCheck size={22} aria-hidden />} title="Set up this instance" text="Create the platform administrator. This account manages AI models and platform settings; it gets no access to other users' workspaces." />
    {error != null && <Failure error={error} />}
    <form onSubmit={handleSubmit(submit)} noValidate>
      <label>Display name<input autoComplete="name" {...register('displayName')} />{errors.displayName && <small className="field-error">{errors.displayName.message}</small>}</label>
      <label>Email<input type="email" autoComplete="username" {...register('email')} />{errors.email && <small className="field-error">{errors.email.message}</small>}</label>
      <label>Password<input type="password" autoComplete="new-password" {...register('password')} />{errors.password && <small className="field-error">{errors.password.message}</small>}</label>
      <label>Administrator setup token<input type="password" autoComplete="off" {...register('setupToken')} />{errors.setupToken && <small className="field-error">{errors.setupToken.message}</small>}</label>
      <Button type="submit" disabled={isSubmitting}>{isSubmitting ? 'Please wait…' : 'Create administrator'}</Button>
    </form>
  </>
}
