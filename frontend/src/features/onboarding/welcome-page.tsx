import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Database, FlaskConical, LogOut, ShieldCheck } from 'lucide-react'
import { useNavigate } from 'react-router-dom'
import { Brand, Failure } from '@/components/common'
import { Button } from '@/components/ui/button'
import { useSignOut } from '@/features/auth/use-sign-out'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import { isWorkspaceAdmin, type AuthProviders, type Connection, type User } from '@/types/api'

/** First-run screen. Returning users never see it again once they pick an option. */
export default function WelcomePage() {
  const session = useWorkspace((state) => state.session)!
  const setSession = useWorkspace((state) => state.setSession)
  const setConnectionId = useWorkspace((state) => state.setConnectionId)
  const navigate = useNavigate()
  const cache = useQueryClient()
  const providers = useQuery({ queryKey: ['auth-providers'], queryFn: () => api<AuthProviders>('/auth/providers', undefined, false) })
  const manage = isWorkspaceAdmin(session.user)
  const signOut = useSignOut()

  const finish = async (path: string) => {
    const user = await api<User>('/onboarding/complete', json('POST'))
    navigate(path, { replace: true })
    setSession({ ...session, user })
  }

  const demo = useMutation({
    mutationFn: async () => {
      const connections = await api<Connection[]>('/onboarding/demo', json('POST'))
      const preferred = connections.find((item) => item.type === 'MYSQL') ?? connections[0]
      if (preferred) setConnectionId(preferred.id)
      await cache.invalidateQueries({ queryKey: ['connections'] })
      await finish('/')
    },
  })
  const connect = useMutation({ mutationFn: () => finish('/connections') })
  const skip = useMutation({ mutationFn: () => finish('/') })
  const busy = demo.isPending || connect.isPending || skip.isPending || signOut.isPending

  return <main className="welcome-shell">
    <section className="welcome-panel" aria-labelledby="welcome-title">
      <header>
        <Brand />
        <h1 id="welcome-title">Welcome, {session.user.displayName.split(/\s+/)[0]}</h1>
        <p>Your personal workspace is ready. Nothing in it is visible to other users or to the platform administrator. How would you like to start?</p>
      </header>
      <div className="welcome-options">
        <article className="welcome-option">
          <span className="feature-icon"><FlaskConical size={22} aria-hidden /></span>
          <h2>Explore demo data</h2>
          <p>Ask questions about a synthetic sales database (customers, orders, products and payments) in MySQL and MongoDB.</p>
          <ul><li>No credentials needed</li><li>Synthetic data only; nothing real</li><li>Remove it any time from Connections</li></ul>
          {providers.data && !providers.data.demo
            ? <p className="muted">Demo data is not available on this instance.</p>
            : <Button disabled={busy || !manage} onClick={() => demo.mutate()}>{demo.isPending ? 'Preparing demo…' : 'Explore demo data'}</Button>}
          {demo.isError && <Failure error={demo.error} />}
        </article>
        <article className="welcome-option">
          <span className="feature-icon"><Database size={22} aria-hidden /></span>
          <h2>Connect your database</h2>
          <p>Add a MySQL or MongoDB database using a dedicated read-only account.</p>
          <ul><li>Queries are validated and strictly read-only</li><li>You choose which tables and fields the AI can see</li><li>Credentials are encrypted and never sent to the AI</li></ul>
          <Button variant="outline" disabled={busy || !manage} onClick={() => connect.mutate()}>{connect.isPending ? 'Opening…' : 'Connect a database'}</Button>
          {!manage && <p className="muted">Ask a workspace owner or administrator to add a connection.</p>}
          {connect.isError && <Failure error={connect.error} />}
        </article>
      </div>
      <p className="welcome-footer"><ShieldCheck size={15} aria-hidden /> AI models are managed by the platform operator. <button type="button" disabled={busy} onClick={() => skip.mutate()}>Skip for now</button></p>
      <p className="welcome-footer">Signed in as {session.user.email}. <button type="button" disabled={busy} onClick={() => signOut.mutate()}><LogOut size={14} aria-hidden /> {signOut.isPending ? 'Signing out…' : 'Sign out'}</button></p>
      {skip.isError && <Failure error={skip.error} />}
    </section>
  </main>
}
