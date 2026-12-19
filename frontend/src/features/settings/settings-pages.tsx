import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { ScrollText, SunMoon, UserPlus } from 'lucide-react'
import { useState, type FormEvent } from 'react'
import { useSearchParams } from 'react-router-dom'
import { EmptyState, Failure, formatDate, Loading, PageHeading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import type { AuthOptions, Identities, User } from '@/types/api'

interface AuditEntry {
  id: string
  userId: string
  operation: string
  connectionId?: string
  correlationId: string
  success: boolean
  durationMs: number
  createdAt: string
}

export function AuditPage() {
  const audit = useQuery({ queryKey: ['audit-logs'], queryFn: ({ signal }) => api<AuditEntry[]>('/audit-logs', { signal }) })
  return <main className="page-content">
    <PageHeading title="Audit logs" description="Review the latest recorded activity in this workspace." />
    {audit.isPending && <Loading label="Loading audit events…" />}
    {audit.isError && <Failure error={audit.error} />}
    {audit.data?.length === 0 && <EmptyState icon={ScrollText} title="No audit events yet" />}
    {!!audit.data?.length && <div className="list-panel table-scroll"><table>
      <thead><tr><th scope="col">Operation</th><th scope="col">Outcome</th><th scope="col">Duration</th><th scope="col">Correlation ID</th><th scope="col">Date</th></tr></thead>
      <tbody>{audit.data.map((event) => <tr key={event.id}><th scope="row">{event.operation.replaceAll('_', ' ').toLowerCase()}</th>
        <td>{event.success ? 'Success' : 'Failed'}</td><td>{event.durationMs} ms</td><td><code>{event.correlationId}</code></td><td>{formatDate(event.createdAt)}</td></tr>)}</tbody>
    </table></div>}
  </main>
}

export function SettingsPage() {
  const theme = useWorkspace((state) => state.theme)
  const toggleTheme = useWorkspace((state) => state.toggleTheme)
  const user = useWorkspace((state) => state.session?.user)
  const options = useQuery({ queryKey: ['auth-options'], queryFn: () => api<AuthOptions>('/auth/options', undefined, false), retry: false })
  const [params] = useSearchParams()
  const linked = params.get('linked')
  return <main className="page-content">
    <PageHeading title="Settings" />
    <section className="form-card"><h2>Your account</h2><dl className="details-grid">
      <div><dt>Name</dt><dd>{user?.displayName}</dd></div><div><dt>Email</dt><dd>{user?.email}</dd></div><div><dt>Role</dt><dd>{user?.role}</dd></div>
    </dl></section>
    <section className="form-card"><h2>Appearance</h2><p>{theme === 'light' ? 'Light' : 'Dark'} mode</p>
      <div><Button variant="outline" onClick={toggleTheme}><SunMoon size={17} />Switch to {theme === 'light' ? 'dark' : 'light'} mode</Button></div>
    </section>
    {linked && <p className="success-message" role="status">{providerLabel(linked)} account linked.</p>}
    {options.data?.publicSignup && <SignInMethods providers={options.data.providers} />}
    {options.data?.publicSignup && user && !user.platformAdmin && <DeleteAccount email={user.email} />}
    {user?.role === 'ADMIN' && <WorkspaceMembers currentUserId={user.id} />}
  </main>
}

const roles = ['ADMIN', 'ANALYST', 'VIEWER'] as const
const roleLabels: Record<User['role'], string> = { ADMIN: 'Administrator', ANALYST: 'Analyst', VIEWER: 'Viewer' }

function MemberRow({ member, currentUserId }: { member: User; currentUserId: string }) {
  const cache = useQueryClient()
  const [role, setRole] = useState(member.role)
  const update = useMutation({
    mutationFn: () => api<User>('/workspace/users/' + encodeURIComponent(member.id) + '/role', json('PUT', { role })),
    onSuccess: (updated) => {
      cache.setQueryData<User[]>(['workspace-users'], (users) => users?.map((user) => user.id === updated.id ? updated : user))
    },
  })

  return <tr>
    <th scope="row">{member.displayName}{member.id === currentUserId && ' (you)'}</th>
    <td>{member.email}</td>
    <td>{member.id === currentUserId ? roleLabels[member.role] : <div className="row-actions">
      <select aria-label={'Role for ' + member.displayName} value={role} disabled={update.isPending} onChange={(event) => setRole(event.target.value as User['role'])}>
        {roles.map((item) => <option key={item} value={item}>{roleLabels[item]}</option>)}
      </select>
      <Button size="sm" variant="outline" disabled={role === member.role || update.isPending} onClick={() => update.mutate()}>Save role</Button>
      {update.isError && <Failure error={update.error} />}
    </div>}</td>
  </tr>
}

function WorkspaceMembers({ currentUserId }: { currentUserId: string }) {
  const cache = useQueryClient()
  const [adding, setAdding] = useState(false)
  const [creating, setCreating] = useState(false)
  const [created, setCreated] = useState(false)
  const [error, setError] = useState<unknown>(null)
  const users = useQuery({ queryKey: ['workspace-users'], queryFn: ({ signal }) => api<User[]>('/workspace/users', { signal }) })

  async function addMember(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const fields = Object.fromEntries(new FormData(event.currentTarget))
    if (new TextEncoder().encode(String(fields.password)).length > 72) {
      setError(new Error('Use a password of at most 72 UTF-8 bytes.'))
      return
    }
    setCreating(true)
    setError(null)
    try {
      await api<User>('/workspace/users', json('POST', fields))
      void cache.invalidateQueries({ queryKey: ['workspace-users'] })
      setAdding(false)
      setCreated(true)
    } catch (exception) {
      setError(exception)
    } finally {
      setCreating(false)
    }
  }

  return <section className="form-card" aria-labelledby="members-heading">
    <div className="card-heading">
      <h2 id="members-heading">Workspace members</h2>
      {!adding && <Button variant="outline" onClick={() => { setError(null); setCreated(false); setAdding(true) }}><UserPlus size={16} />Add member</Button>}
    </div>
    {adding && <form onSubmit={(event) => void addMember(event)}>
      <div className="form-grid">
        <label>Display name<input name="displayName" autoFocus required maxLength={120} /></label>
        <label>Email<input name="email" type="email" required maxLength={254} /></label>
        <label>Password<input name="password" type="password" required minLength={12} maxLength={72} autoComplete="new-password" /></label>
        <label>Role<select name="role" defaultValue="ANALYST">
          {roles.map((role) => <option key={role} value={role}>{roleLabels[role]}</option>)}
        </select></label>
      </div>
      {error != null && <Failure error={error} />}
      <div className="form-actions">
        <Button variant="ghost" disabled={creating} onClick={() => setAdding(false)}>Cancel</Button>
        <Button type="submit" disabled={creating}>{creating ? 'Creating…' : 'Create member'}</Button>
      </div>
    </form>}
    {created && <p className="success-message" role="status">Workspace member added.</p>}
    {users.isPending && <Loading label="Loading workspace members…" />}
    {users.isError && <Failure error={users.error} />}
    {users.data && <div className="table-scroll"><table>
      <thead><tr><th scope="col">Name</th><th scope="col">Email</th><th scope="col">Role</th></tr></thead>
      <tbody>{users.data.map((member) => <MemberRow key={member.id + ':' + member.role} member={member} currentUserId={currentUserId} />)}</tbody>
    </table></div>}
  </section>
}

function providerLabel(provider: string) {
  return provider === 'github' ? 'GitHub' : provider === 'google' ? 'Google' : provider
}

function SignInMethods({ providers }: { providers: string[] }) {
  const cache = useQueryClient()
  const identities = useQuery({ queryKey: ['identities'], queryFn: ({ signal }) => api<Identities>('/auth/identities', { signal }) })
  const link = useMutation({
    mutationFn: (provider: string) => api<{ url: string }>('/auth/oauth2/link/' + encodeURIComponent(provider), json('POST')),
    onSuccess: ({ url }) => window.location.assign(url),
  })
  const unlink = useMutation({
    mutationFn: (provider: string) => api<void>('/auth/identities/' + encodeURIComponent(provider), json('DELETE')),
    onSuccess: () => cache.invalidateQueries({ queryKey: ['identities'] }),
  })
  const busy = link.isPending || unlink.isPending

  return <section className="form-card" aria-labelledby="methods-heading">
    <h2 id="methods-heading">Sign-in methods</h2>
    {identities.isPending && <Loading label="Loading sign-in methods…" />}
    {identities.isError && <Failure error={identities.error} />}
    {identities.data && <div className="table-scroll"><table>
      <thead><tr><th scope="col">Method</th><th scope="col">Details</th><th scope="col">Actions</th></tr></thead>
      <tbody>
        {identities.data.hasPassword && <tr><th scope="row">Password</th><td>Email and password</td><td /></tr>}
        {providers.map((provider) => {
          const identity = identities.data.identities.find((item) => item.provider === provider)
          const label = providerLabel(provider)
          return <tr key={provider}>
            <th scope="row">{label}</th>
            <td>{identity ? 'Linked as ' + identity.email : 'Not linked'}</td>
            <td>{identity
              ? <Button size="sm" variant="outline" disabled={busy} onClick={() => unlink.mutate(provider)}>Unlink {label}</Button>
              : <Button size="sm" variant="outline" disabled={busy} onClick={() => link.mutate(provider)}>Link {label}</Button>}</td>
          </tr>
        })}
      </tbody>
    </table></div>}
    {link.isError && <Failure error={link.error} />}
    {unlink.isError && <Failure error={unlink.error} />}
  </section>
}

function DeleteAccount({ email }: { email: string }) {
  const cache = useQueryClient()
  const setSession = useWorkspace((state) => state.setSession)
  const [open, setOpen] = useState(false)
  const [confirmEmail, setConfirmEmail] = useState('')
  const remove = useMutation({
    mutationFn: () => api<void>('/auth/account', json('DELETE', { confirmEmail })),
    onSuccess: async () => {
      await cache.cancelQueries()
      cache.clear()
      setSession(null)
    },
  })

  return <section className="form-card" aria-labelledby="delete-heading">
    <h2 id="delete-heading">Delete account</h2>
    <p>Permanently delete your account and all of its data. This cannot be undone.</p>
    {!open ? <div><Button variant="danger" onClick={() => setOpen(true)}>Delete account</Button></div> : <form onSubmit={(event) => { event.preventDefault(); remove.mutate() }}>
      <label>Type your email to confirm<input value={confirmEmail} autoComplete="off" onChange={(event) => setConfirmEmail(event.target.value)} /></label>
      {remove.isError && <Failure error={remove.error} />}
      <div className="form-actions">
        <Button variant="ghost" disabled={remove.isPending} onClick={() => { setOpen(false); setConfirmEmail('') }}>Cancel</Button>
        <Button type="submit" variant="danger" disabled={confirmEmail !== email || remove.isPending}>Permanently delete account</Button>
      </div>
    </form>}
  </section>
}
