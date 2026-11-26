import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { FlaskConical, Play } from 'lucide-react'
import { EmptyState, Failure, formatDate, Loading, PageHeading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { useConnections } from '@/hooks/data'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import { cellValue } from '@/features/visualization/data-table'

interface Benchmark {
  id: string
  connectionId: string
  model: string
  datasetVersion: string
  status: 'RUNNING' | 'COMPLETED' | 'FAILED'
  startedAt: string
  completedAt?: string
  totalCases: number
  passedCases: number
  durationMs: number
  cases: { question: string; expected: unknown; actual: unknown; passed: boolean; durationMs: number; databaseMs?: number; attempts?: number; promptTokens?: number; completionTokens?: number; errorCode?: string }[]
}

function BenchmarkCard({ run }: { run: Benchmark }) {
  return <article className="form-card">
    <div className="card-heading"><div><h2>{run.model}</h2><p>{formatDate(run.startedAt)} · Dataset {run.datasetVersion}</p></div>
      <span className="small-tag">{run.status.toLowerCase()}</span></div>
    {run.status === 'RUNNING' ? <Loading label="Running benchmark cases…" /> : <>
      <dl className="details-grid"><div><dt>Passed cases</dt><dd>{run.passedCases} / {run.totalCases}</dd></div>
        <div><dt>Duration</dt><dd>{run.durationMs} ms</dd></div><div><dt>Completed</dt><dd>{formatDate(run.completedAt)}</dd></div></dl>
      {!!run.cases.length && <div className="table-scroll"><table>
        <thead><tr><th scope="col">Question</th><th scope="col">Expected</th><th scope="col">Actual</th><th scope="col">Duration</th><th scope="col">Outcome</th></tr></thead>
        <tbody>{run.cases.map((item, index) => <tr key={index}><th scope="row">{item.question}</th><td>{cellValue(item.expected)}</td><td>{cellValue(item.actual)}</td>
          <td>{item.durationMs} ms{item.databaseMs != null && <small className="block muted">{item.databaseMs} ms database</small>}</td><td>{item.passed ? 'Passed' : item.errorCode || 'Failed'}</td></tr>)}</tbody>
      </table></div>}
    </>}
  </article>
}

export default function BenchmarksPage() {
  const connectionId = useWorkspace((state) => state.connectionId)
  const model = useWorkspace((state) => state.model)
  const connections = useConnections()
  const connection = connections.data?.find(({ id }) => id === connectionId)
  const cache = useQueryClient()
  const results = useQuery({
    queryKey: ['benchmarks'],
    queryFn: ({ signal }) => api<Benchmark[]>('/benchmarks', { signal }),
    refetchInterval: (query) => query.state.data?.some(({ status }) => status === 'RUNNING') ? 2000 : false,
  })
  const run = useMutation({
    mutationFn: () => api<Benchmark>('/benchmarks', json('POST', { connectionId, model: model || undefined })),
    onSuccess: (result) => {
      cache.setQueryData<Benchmark[]>(['benchmarks'], (prior) => [result, ...(prior ?? []).filter(({ id }) => id !== result.id)])
      void cache.invalidateQueries({ queryKey: ['benchmarks'] })
    },
  })
  return <main className="page-content">
    <PageHeading title="Benchmarks" description={connection ? 'Run the synthetic benchmark suite against ' + connection.name + '.' : 'Select a synthetic demo database to evaluate the chosen model.'}
      action={<Button disabled={!connection || run.isPending || results.data?.some(({ status }) => status === 'RUNNING')} onClick={() => run.mutate()}><Play size={16} /> Run benchmark</Button>} />
    {run.isError && <Failure error={run.error} />}
    {results.isPending && <Loading label="Loading benchmark results…" />}
    {results.isError && <Failure error={results.error} />}
    {results.data?.length === 0 && <EmptyState icon={FlaskConical} title="No benchmark runs yet" />}
    {results.data?.map((result) => <BenchmarkCard key={result.id} run={result} />)}
  </main>
}
