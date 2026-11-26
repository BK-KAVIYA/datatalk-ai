import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Bookmark, History, Play, Trash2, X } from 'lucide-react'
import { useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { EmptyState, Failure, formatDate, Loading, PageHeading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { ExportActions } from '@/features/reports/exports'
import { QueryOutput } from '@/features/visualization/query-output'
import { useConnections } from '@/hooks/data'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import type { QueryArtifact, QueryResult, SavedQuery } from '@/types/api'

const pageSize = 30

function QueryCard({ queryId }: { queryId: string }) {
  const query = useQuery({ queryKey: ['query', queryId], queryFn: ({ signal }) => api<QueryArtifact>('/queries/' + queryId, { signal }) })
  const allowed = useWorkspace((state) => state.session?.user.role !== 'VIEWER')
  const rerun = useMutation({ mutationFn: () => api<QueryResult>('/queries/' + queryId + '/rerun', json('POST')) })
  if (query.isPending) return <Loading label="Loading query details…" />
  if (query.isError) return <Failure error={query.error} />
  return <section className="form-card">
    <div className="card-heading"><div><h2>{query.data.question}</h2><p>{formatDate(query.data.createdAt)} · {query.data.model}</p></div><Button asChild variant="ghost" size="icon" aria-label="Close query details"><Link to="/history"><X size={18} /></Link></Button></div>
    {!rerun.data && <>
      <p>{query.data.summary}</p>
      <dl className="details-grid"><div><dt>Rows returned</dt><dd>{query.data.rowCount}</dd></div><div><dt>Duration</dt><dd>{query.data.durationMs} ms</dd></div><div><dt>Limited result</dt><dd>{query.data.truncated ? 'Yes' : 'No'}</dd></div></dl>
      <details><summary>Universal query plan</summary><pre>{JSON.stringify(query.data.query, null, 2)}</pre></details>
    </>}
    <div className="row-actions"><Button variant="outline" disabled={rerun.isPending} onClick={() => rerun.mutate()}><Play size={15} />{rerun.isPending ? 'Running…' : 'Rerun query'}</Button>{allowed && !rerun.data && <ExportActions queryId={queryId} />}</div>
    {rerun.isError && <Failure error={rerun.error} />}
    {rerun.data && <QueryOutput queryId={queryId} analysis={{
      summary: 'The query returned ' + rerun.data.rows.length + ' rows from the current database.', model: query.data.model,
      query: query.data.query, chart: query.data.chart ?? null, result: rerun.data, durationMs: rerun.data.durationMs, attempts: 1,
    }} />}
  </section>
}

function Pagination({ page, advance, back, available }: { page: number; advance: () => void; back: () => void; available: number }) {
  return <div className="table-footer"><span>Page {page + 1}</span><div className="row-actions">
    <Button variant="outline" size="sm" onClick={back} disabled={page === 0}>Previous</Button>
    <Button variant="outline" size="sm" onClick={advance} disabled={available < pageSize}>Next</Button>
  </div></div>
}

export function QueryHistoryPage() {
  const [page, setPage] = useState(0)
  const [search] = useSearchParams()
  const selected = search.get('query')
  const connections = useConnections()
  const history = useQuery({ queryKey: ['query-history', page], queryFn: ({ signal }) => api<QueryArtifact[]>('/queries/history?page=' + page + '&size=' + pageSize, { signal }) })
  return <main className="page-content">
    <PageHeading title="Query history" description="Inspect and rerun your previous analytics queries." />
    {selected && <QueryCard key={selected} queryId={selected} />}
    {history.isPending && <Loading label="Loading query history…" />}
    {history.isError && <Failure error={history.error} />}
    {history.data?.length === 0 && <EmptyState icon={History} title="No queries on this page" action={page ? undefined : <Button asChild variant="outline"><Link to="/">Open analytics</Link></Button>} />}
    {history.data && <div className="list-panel">
      {!!history.data.length && <div className="table-scroll"><table><thead><tr><th scope="col">Question</th><th scope="col">Connection</th><th scope="col">Rows</th><th scope="col">Run time</th><th scope="col">Date</th></tr></thead>
        <tbody>{history.data.map((query) => <tr key={query.id}>
          <th scope="row"><Link className="text-link" to={'/history?query=' + encodeURIComponent(query.id)}>{query.question}</Link></th>
          <td>{connections.data?.find(({ id }) => id === query.connectionId)?.name ?? '—'}</td><td>{query.rowCount}</td><td>{query.durationMs} ms</td><td>{formatDate(query.createdAt)}</td>
        </tr>)}</tbody></table></div>}
      <Pagination page={page} available={history.data.length} advance={() => setPage(page + 1)} back={() => setPage(page - 1)} />
    </div>}
  </main>
}

function SavedCard({ saved }: { saved: SavedQuery }) {
  const cache = useQueryClient()
  const allowed = useWorkspace((state) => state.session?.user.role !== 'VIEWER')
  const [confirm, setConfirm] = useState(false)
  const rerun = useMutation({ mutationFn: () => api<QueryResult>('/saved-queries/' + saved.id + '/rerun', json('POST')) })
  const remove = useMutation({
    mutationFn: () => api<void>('/saved-queries/' + saved.id, json('DELETE')),
    onSuccess: () => { void cache.invalidateQueries({ queryKey: ['saved-queries'] }) },
  })
  return <article className="form-card">
    <div className="card-heading">
      <div><h2>{saved.title}</h2><p>Saved {formatDate(saved.createdAt)}</p></div>
      <div className="row-actions"><Button variant="outline" size="sm" disabled={rerun.isPending} onClick={() => rerun.mutate()}><Play size={15} />{rerun.isPending ? 'Running…' : 'Run query'}</Button>
        {allowed && <Button variant="ghost" size="icon" aria-label={'Remove ' + saved.title} onClick={() => setConfirm(!confirm)}><Trash2 size={16} /></Button>}
      </div>
    </div>
    {confirm && <div className="inline-confirm"><span>Remove this saved query?</span><Button size="sm" variant="danger" onClick={() => remove.mutate()} disabled={remove.isPending}>Remove</Button><Button size="sm" variant="ghost" onClick={() => setConfirm(false)}>Cancel</Button></div>}
    {rerun.isError && <Failure error={rerun.error} />}
    {remove.isError && <Failure error={remove.error} />}
    {rerun.data && <QueryOutput analysis={{
      summary: 'The query returned ' + rerun.data.rows.length + ' rows from the current database.', model: 'Saved query',
      query: saved.query, chart: saved.chart ?? null, result: rerun.data, durationMs: rerun.data.durationMs, attempts: 1,
    }} />}
  </article>
}

export function SavedQueriesPage() {
  const [page, setPage] = useState(0)
  const saved = useQuery({ queryKey: ['saved-queries', page], queryFn: ({ signal }) => api<SavedQuery[]>('/saved-queries?page=' + page + '&size=' + pageSize, { signal }) })
  return <main className="page-content">
    <PageHeading title="Saved queries" description="Run a saved query against the current data in its source database." />
    {saved.isPending && <Loading label="Loading saved queries…" />}
    {saved.isError && <Failure error={saved.error} />}
    {saved.data?.length === 0 && <EmptyState icon={Bookmark} title="No saved queries on this page" description={page ? undefined : 'Save useful queries from an analytics result.'} />}
    {saved.data?.map((query) => <SavedCard key={query.id} saved={query} />)}
    {saved.data && <Pagination page={page} available={saved.data.length} advance={() => setPage(page + 1)} back={() => setPage(page - 1)} />}
  </main>
}
