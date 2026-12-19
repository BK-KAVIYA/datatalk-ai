import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Users } from 'lucide-react'
import { useState, type FormEvent } from 'react'
import { EmptyState, Failure, formatDate, Loading, PageHeading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { api, json } from '@/services/api'
import type { PlatformUser } from '@/types/api'

const pageSize = 25

export default function PlatformUsersPage() {
  const cache = useQueryClient()
  const [draft, setDraft] = useState('')
  const [query, setQuery] = useState('')
  const [page, setPage] = useState(0)
  const key = ['platform-users', query, page]
  const users = useQuery({
    queryKey: key,
    queryFn: ({ signal }) => api<PlatformUser[]>('/admin/users?query=' + encodeURIComponent(query) + '&page=' + page, { signal }),
  })
  const toggle = useMutation({
    mutationFn: (user: PlatformUser) => api<{ id: string; enabled: boolean }>('/admin/users/' + encodeURIComponent(user.id) + '/enabled', json('PUT', { enabled: !user.enabled })),
    onSuccess: (updated) => {
      cache.setQueryData<PlatformUser[]>(key, (items) => items?.map((item) => item.id === updated.id ? { ...item, enabled: updated.enabled } : item))
    },
  })

  function search(event: FormEvent) {
    event.preventDefault()
    setPage(0)
    setQuery(draft.trim())
  }

  return <main className="page-content">
    <PageHeading title="Platform users" description="Everyone with an account on this DataTalk instance." />
    <form className="row-actions" role="search" onSubmit={search}>
      <input aria-label="Search users" placeholder="Search by name or email" value={draft} onChange={(event) => setDraft(event.target.value)} />
      <Button type="submit" variant="outline">Search</Button>
    </form>
    {users.isPending && <Loading label="Loading users…" />}
    {users.isError && <Failure error={users.error} />}
    {toggle.isError && <Failure error={toggle.error} />}
    {users.data?.length === 0 && <EmptyState icon={Users} title="No users found" />}
    {!!users.data?.length && <div className="list-panel table-scroll"><table>
      <thead><tr><th scope="col">Name</th><th scope="col">Email</th><th scope="col">Sign-in</th><th scope="col">Joined</th><th scope="col">Last seen</th><th scope="col">Today</th><th scope="col">This month</th><th scope="col">Status</th></tr></thead>
      <tbody>{users.data.map((user) => <tr key={user.id}>
        <th scope="row">{user.displayName}</th><td>{user.email}</td><td>{user.providers.join(', ') || 'Password'}</td>
        <td>{formatDate(user.createdAt)}</td><td>{formatDate(user.lastSeenAt)}</td><td>{user.questionsToday}</td><td>{user.questionsThisMonth}</td>
        <td><div className="row-actions">{user.enabled ? 'Enabled' : 'Disabled'}
          <Button size="sm" variant="outline" disabled={toggle.isPending} onClick={() => toggle.mutate(user)}>{user.enabled ? 'Disable' : 'Enable'} {user.displayName}</Button></div></td>
      </tr>)}</tbody>
    </table></div>}
    <div className="form-actions">
      <Button variant="outline" disabled={page === 0 || users.isFetching} onClick={() => setPage(page - 1)}>Previous</Button>
      <Button variant="outline" disabled={(users.data?.length ?? 0) < pageSize || users.isFetching} onClick={() => setPage(page + 1)}>Next</Button>
    </div>
  </main>
}
