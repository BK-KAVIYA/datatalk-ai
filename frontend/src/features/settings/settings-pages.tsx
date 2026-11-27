import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { LogOut, MonitorSmartphone, ScrollText, SunMoon, UserPlus } from 'lucide-react'
import { useState, type FormEvent } from 'react'
import { EmptyState, Failure, formatDate, Loading, PageHeading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import { isWorkspaceAdmin, type LoginSession, type User } from '@/types/api'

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
  return <main className="page-content">
    <PageHeading title="Settings" />
    <ProfileCard />
    <section className="form-card"><h2>Appearance</h2><p>{theme === 'light' ? 'Light' : 'Dark'} mode</p>
      <div><Button variant="outline" onClick={toggleTheme}><SunMoon size={17} />Switch to {theme === 'light' ? 'dark' : 'light'} mode</Button></div>
    </section>
    <PasswordCard />
    <SessionsCard />
    {isWorkspaceAdmin(user) && user && <WorkspaceMembers currentUserId={user.id} />}
  </main>
}

const platformLabels: Record<User['platformRole'], string> = { SUPER_ADMIN: 'Platform administrator', USER: 'User' }

function ProfileCard() {
  const session = useWorkspace((state) => state.session)
  const setSession = useWorkspace((state) => state.setSession)
  const [editing, setEditing] = useState(false)
  const save = useMutation({
    mutationFn: (displayName: string) => api<User>('/auth/me', json('PUT', { displayName })),
    onSuccess: (user) => { if (session) setSession({ ...session, user }); setEditing(false) },
  })
  const user = session?.user
  if (!user) return null
  return <section className="form-card">
    <div className="card-heading"><h2>Your account</h2>
      {!editing && <Button size="sm" variant="outline" onClick={() => setEditing(true)}>Edit name</Button>}</div>
    {editing ? <form onSubmit={(event) => { event.preventDefault(); save.mutate(String(new FormData(event.currentTarget).get('displayName'))) }}>
      <div className="form-grid"><label>Display name<input name="displayName" defaultValue={user.displayName} required maxLength={120} autoFocus /></label></div>
      {save.isError && <Failure error={save.error} />}
      <div className="form-actions"><Button variant="ghost" onClick={() => setEditing(false)}>Cancel</Button><Button type="submit" disabled={save.isPending}>Save</Button></div>
    </form> : <dl className="details-grid">
      <div><dt>Name</dt><dd>{user.displayName}</dd></div><div><dt>Email</dt><dd>{user.email}</dd></div>
      <div><dt>Workspace role</dt><dd>{roleLabels[user.role]}</dd></div><div><dt>Platform role</dt><dd>{platformLabels[user.platformRole]}</dd></div>
      <div><dt>Sign-in methods</dt><dd>{[user.hasPassword && 'Password', user.google && 'Google'].filter(Boolean).join(', ') || '—'}</dd></div>
    </dl>}
  </section>
}

function PasswordCard() {
  const user = useWorkspace((state) => state.session?.user)
  const [error, setError] = useState<unknown>(null)
  const [saved, setSaved] = useState(false)
  const [saving, setSaving] = useState(false)
  const cache = useQueryClient()
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const form = event.currentTarget
    const fields = Object.fromEntries(new FormData(form)) as Record<string, string>
    setError(null)
    setSaved(false)
    if (fields.newPassword !== fields.confirm) return setError(new Error('The new passwords do not match.'))
    if (fields.newPassword.length < 12 || new TextEncoder().encode(fields.newPassword).length > 72) {
      return setError(new Error('Use at least 12 characters and at most 72 UTF-8 bytes.'))
    }
    setSaving(true)
    try {
      await api('/auth/password', json('PUT', { currentPassword: fields.currentPassword ?? '', newPassword: fields.newPassword }))
      form.reset()
      setSaved(true)
      void cache.invalidateQueries({ queryKey: ['login-sessions'] })
    } catch (exception) {
      setError(exception)
    } finally {
      setSaving(false)
    }
  }
  if (!user) return null
  return <section className="form-card">
    <h2>{user.hasPassword ? 'Change password' : 'Password'}</h2>
    {user.hasPassword ? <form onSubmit={(event) => void submit(event)}>
      <div className="form-grid">
        <label>Current password<input name="currentPassword" type="password" required autoComplete="current-password" /></label>
        <label>New password<input name="newPassword" type="password" required minLength={12} autoComplete="new-password" /></label>
        <label>Confirm new password<input name="confirm" type="password" required minLength={12} autoComplete="new-password" /></label>
      </div>
      {error != null && <Failure error={error} />}
      {saved && <p className="success-message" role="status">Password changed. Your other sessions were signed out.</p>}
      <div className="form-actions"><Button type="submit" disabled={saving}>{saving ? 'Saving…' : 'Change password'}</Button></div>
    </form> : <p className="muted">You sign in with Google, so this account has no password. To add one, sign out and use “Forgot password?” with {user.email}.</p>}
  </section>
}

function describeAgent(agent?: string) {
  if (!agent) return 'Unknown device'
  const browser = /Edg\//.test(agent) ? 'Edge' : /Chrome\//.test(agent) ? 'Chrome' : /Firefox\//.test(agent) ? 'Firefox' : /Safari\//.test(agent) ? 'Safari' : 'Browser'
  const system = /Windows/.test(agent) ? 'Windows' : /iPhone|iPad/.test(agent) ? 'iOS' : /Mac OS X/.test(agent) ? 'macOS' : /Android/.test(agent) ? 'Android' : /Linux/.test(agent) ? 'Linux' : ''
  return system ? `${browser} on ${system}` : browser
}

function SessionsCard() {
  const cache = useQueryClient()
  const sessions = useQuery({ queryKey: ['login-sessions'], queryFn: ({ signal }) => api<LoginSession[]>('/auth/sessions', { signal }) })
  const refresh = () => void cache.invalidateQueries({ queryKey: ['login-sessions'] })
  const revoke = useMutation({ mutationFn: (id: string) => api<void>('/auth/sessions/' + encodeURIComponent(id), json('DELETE')), onSuccess: refresh })
  const revokeOthers = useMutation({ mutationFn: () => api<{ revoked: number }>('/auth/sessions/revoke-others', json('POST')), onSuccess: refresh })
  const others = sessions.data?.filter((item) => !item.current).length ?? 0
  return <section className="form-card" aria-labelledby="sessions-heading">
    <div className="card-heading">
      <div><h2 id="sessions-heading">Active sessions</h2><p>Devices currently signed in to your account.</p></div>
      {others > 0 && <Button size="sm" variant="outline" disabled={revokeOthers.isPending} onClick={() => revokeOthers.mutate()}><LogOut size={15} />Sign out other sessions</Button>}
    </div>
    {sessions.isPending && <Loading label="Loading sessions…" />}
    {sessions.isError && <Failure error={sessions.error} />}
    {(revoke.isError || revokeOthers.isError) && <Failure error={revoke.error ?? revokeOthers.error} />}
    {sessions.data && <div className="table-scroll"><table>
      <thead><tr><th scope="col">Device</th><th scope="col">IP address</th><th scope="col">Last active</th><th scope="col">Signed in</th><th scope="col"><span className="sr-only">Actions</span></th></tr></thead>
      <tbody>{sessions.data.map((item) => <tr key={item.id}>
        <th scope="row"><span className="session-device"><MonitorSmartphone size={15} aria-hidden /><span>{describeAgent(item.userAgent)}{item.current && ' (this device)'}{item.remembered && <small className="muted"> · remembered</small>}</span></span></th>
        <td>{item.ipAddress ?? '—'}</td><td>{formatDate(item.lastUsedAt)}</td><td>{formatDate(item.createdAt)}</td>
        <td>{!item.current && <Button size="sm" variant="ghost" disabled={revoke.isPending} onClick={() => revoke.mutate(item.id)}>Sign out</Button>}</td>
      </tr>)}</tbody>
    </table></div>}
  </section>
}

const roles = ['ADMIN', 'ANALYST', 'VIEWER'] as const
const roleLabels: Record<User['role'], string> = { OWNER: 'Owner', ADMIN: 'Administrator', ANALYST: 'Analyst', VIEWER: 'Viewer' }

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
    <td>{member.id === currentUserId || member.role === 'OWNER' ? roleLabels[member.role] : <div className="row-actions">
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
