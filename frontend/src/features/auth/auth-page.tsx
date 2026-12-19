import { zodResolver } from '@hookform/resolvers/zod'
import { Database, LockKeyhole, Sparkles } from 'lucide-react'
import { useState } from 'react'
import { useLocation, useSearchParams } from 'react-router-dom'
import { useForm } from 'react-hook-form'
import { useQuery } from '@tanstack/react-query'
import { z } from 'zod'
import { Brand, Failure, Loading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import type { AuthOptions, Session } from '@/types/api'
import { authErrorMessage } from './auth-errors'
import { Turnstile } from './turnstile'

const fields = z.object({
  email: z.email('Enter a valid email address.'),
  password: z.string().min(1, 'Enter your password.'),
  displayName: z.string(),
  setupToken: z.string(),
})

type AuthFields = z.infer<typeof fields>

const providerNames = { google: 'Google', github: 'GitHub' } as const

const signupFields = z.object({
  displayName: z.string().trim().min(1, 'Enter a display name.'),
  email: z.email('Enter a valid email address.'),
  password: z.string().refine((value) => value.length >= 12 && new TextEncoder().encode(value).length <= 72, 'Use at least 12 characters and at most 72 UTF-8 bytes.'),
})

type SignupFields = z.infer<typeof signupFields>

function SignupForm({ siteKey, onError }: { siteKey: string | null; onError: (error: unknown) => void }) {
  const setSession = useWorkspace((state) => state.setSession)
  const [token, setToken] = useState<string | null>(null)
  const [widget, setWidget] = useState(0)
  const { register, handleSubmit, formState: { errors, isSubmitting } } = useForm<SignupFields>({
    resolver: zodResolver(signupFields),
    defaultValues: { displayName: '', email: '', password: '' },
  })
  async function submit(values: SignupFields) {
    onError(null)
    try {
      setSession(await api<Session>('/auth/signup', json('POST', { ...values, displayName: values.displayName.trim(), captchaToken: token }), false))
    } catch (exception) {
      onError(exception)
      setToken(null)
      setWidget((count) => count + 1)
    }
  }
  return <form onSubmit={handleSubmit(submit)}>
    <label>Display name<input autoComplete="name" {...register('displayName')} />{errors.displayName && <small className="field-error">{errors.displayName.message}</small>}</label>
    <label>Email<input type="email" autoComplete="username" {...register('email')} />{errors.email && <small className="field-error">{errors.email.message}</small>}</label>
    <label>Password<input type="password" autoComplete="new-password" {...register('password')} />{errors.password && <small className="field-error">{errors.password.message}</small>}</label>
    {siteKey && <Turnstile key={widget} siteKey={siteKey} onToken={setToken} />}
    <Button type="submit" disabled={isSubmitting || (siteKey != null && !token)}>{isSubmitting ? 'Please wait…' : 'Create account'}</Button>
  </form>
}

export default function AuthPage() {
  const setSession = useWorkspace((state) => state.setSession)
  const setup = useQuery({ queryKey: ['initial-setup'], queryFn: () => api<{ required: boolean }>('/auth/setup', undefined, false), retry: false })
  const options = useQuery({ queryKey: ['auth-options'], queryFn: () => api<AuthOptions>('/auth/options', undefined, false), retry: false })
  const [error, setError] = useState<unknown>(null)
  const [tab, setTab] = useState<'signin' | 'signup'>('signin')
  const [params] = useSearchParams()
  const location = useLocation()
  const code = params.get('error') ?? (location.pathname === '/auth/complete' ? 'oauth_failed' : null)
  const { register, handleSubmit, setError: setFieldError, formState: { errors, isSubmitting } } = useForm<AuthFields>({
    resolver: zodResolver(fields),
    defaultValues: { email: '', password: '', displayName: '', setupToken: '' },
  })
  const required = setup.data?.required
  const providers = required ? [] : options.data?.providers ?? []
  const canSignUp = !required && options.data?.emailSignup === true
  const signingUp = canSignUp && tab === 'signup'

  async function authenticate(values: AuthFields) {
    setError(null)
    if (required) {
      if (!values.displayName.trim()) return setFieldError('displayName', { message: 'Enter a display name.' })
      if (!values.setupToken) return setFieldError('setupToken', { message: 'Enter the administrator setup token.' })
      if (values.password.length < 12 || new TextEncoder().encode(values.password).length > 72) {
        return setFieldError('password', { message: 'Use at least 12 characters and at most 72 UTF-8 bytes.' })
      }
    }
    try {
      const input = required ? values : { email: values.email, password: values.password }
      const session = await api<Session>(required ? '/auth/setup' : '/auth/login', json('POST', input), false)
      setSession(session)
    } catch (exception) {
      setError(exception)
    }
  }

  return (
    <main className="auth-shell">
      <aside className="auth-brand-panel">
        <Brand />
        <div className="auth-message">
          <span className="auth-insight-icon"><Sparkles aria-hidden /></span>
          <h1>Talk to your data.<br />Turn questions into insights.</h1>
          <p>Explore your databases in plain language and see the queries behind each answer.</p>
        </div>
        <span className="auth-footer"><Database size={17} aria-hidden /> Self-hosted database analytics</span>
      </aside>
      <section className="auth-content">
        <div className="auth-form">
          <span className="feature-icon"><LockKeyhole size={22} aria-hidden /></span>
          {setup.isPending ? <Loading label="Checking workspace…" /> : <>
            <h2>{required ? 'Create your workspace' : signingUp ? 'Create your account' : 'Sign in'}</h2>
            <p>{required ? 'Create the initial administrator for this DataTalk AI instance.' : 'Open your DataTalk AI workspace.'}</p>
            {setup.isError && <Failure error={setup.error} />}
            {error != null ? <Failure error={error} /> : code && !required && <Failure error={new Error(authErrorMessage(code))} />}
            {canSignUp && <div role="tablist" className="auth-tabs">
              <button type="button" role="tab" aria-selected={!signingUp} onClick={() => { setTab('signin'); setError(null) }}>Sign in</button>
              <button type="button" role="tab" aria-selected={signingUp} onClick={() => { setTab('signup'); setError(null) }}>Create account</button>
            </div>}
            {signingUp ? <SignupForm siteKey={options.data?.turnstileSiteKey ?? null} onError={setError} /> : <form onSubmit={handleSubmit(authenticate)}>
              {required && <label>Display name<input autoComplete="name" {...register('displayName')} />{errors.displayName && <small className="field-error">{errors.displayName.message}</small>}</label>}
              <label>Email<input type="email" autoComplete="username" {...register('email')} />{errors.email && <small className="field-error">{errors.email.message}</small>}</label>
              <label>Password<input type="password" autoComplete={required ? 'new-password' : 'current-password'} {...register('password')} />{errors.password && <small className="field-error">{errors.password.message}</small>}</label>
              {required && <label>Administrator setup token<input type="password" autoComplete="off" {...register('setupToken')} />{errors.setupToken && <small className="field-error">{errors.setupToken.message}</small>}</label>}
              <Button type="submit" disabled={isSubmitting}>{isSubmitting ? 'Please wait…' : required ? 'Create workspace' : 'Sign in'}</Button>
            </form>}
            {providers.length > 0 && <div className="auth-providers">
              {providers.map((provider) => <Button key={provider} type="button" variant="outline" onClick={() => window.location.assign(`/api/v1/auth/oauth2/authorization/${provider}`)}>Continue with {providerNames[provider]}</Button>)}
            </div>}
          </>}
        </div>
      </section>
    </main>
  )
}
