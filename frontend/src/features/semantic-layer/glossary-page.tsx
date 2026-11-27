import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { BookOpen, Calculator, Plus, Trash2 } from 'lucide-react'
import { useState } from 'react'
import { EmptyState, Failure, Loading, PageHeading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { useConnections, useSchema } from '@/hooks/data'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import { isWorkspaceAdmin } from '@/types/api'

interface Term {
  id: string
  name: string
  definition: string
}

interface Metric {
  id: string
  name: string
  displayName: string
  source: string
  connectionId: string
  formula: string
  unit: string
  aliases: string[]
}

function TermForm({ close }: { close: () => void }) {
  const cache = useQueryClient()
  const [name, setName] = useState('')
  const [definition, setDefinition] = useState('')
  const create = useMutation({
    mutationFn: () => api<Term>('/glossary', json('POST', { name: name.trim(), definition: definition.trim() })),
    onSuccess: () => { void cache.invalidateQueries({ queryKey: ['glossary'] }); close() },
  })
  return <form className="form-card" onSubmit={(event) => { event.preventDefault(); create.mutate() }}>
    <h2>New term</h2>
    <label>Term<input autoFocus required maxLength={100} value={name} onChange={(event) => setName(event.target.value)} /></label>
    <label>Definition<textarea required maxLength={1000} rows={3} value={definition} onChange={(event) => setDefinition(event.target.value)} /></label>
    {create.isError && <Failure error={create.error} />}
    <div className="form-actions"><Button variant="ghost" onClick={close}>Cancel</Button><Button type="submit" disabled={create.isPending || !name.trim() || !definition.trim()}>Save term</Button></div>
  </form>
}

function MetricForm({ close }: { close: () => void }) {
  const cache = useQueryClient()
  const connections = useConnections()
  const initialConnectionId = useWorkspace((state) => state.connectionId)
  const [connectionId, setConnectionId] = useState(initialConnectionId)
  const [source, setSource] = useState('')
  const schema = useSchema(connectionId || undefined)
  const create = useMutation({
    mutationFn: (input: FormData) => api<Metric>('/business-metrics', json('POST', {
      ...Object.fromEntries(input),
      aliases: String(input.get('aliases') ?? '').split(',').map((alias) => alias.trim()).filter(Boolean),
      connectionId,
      source,
    })),
    onSuccess: () => { void cache.invalidateQueries({ queryKey: ['business-metrics'] }); close() },
  })
  return <form className="form-card" onSubmit={(event) => { event.preventDefault(); create.mutate(new FormData(event.currentTarget)) }}>
    <h2>New business metric</h2>
    <div className="form-grid">
      <label>Identifier<input name="name" autoFocus required pattern="[A-Za-z][A-Za-z0-9_]{0,63}" placeholder="net_margin" /></label>
      <label>Display name<input name="displayName" required maxLength={120} /></label>
      <label>Database<select value={connectionId} onChange={(event) => { setConnectionId(event.target.value); setSource('') }} required>
        <option value="">Choose a database</option>{connections.data?.filter((item) => item.enabled).map(({ id, name }) => <option key={id} value={id}>{name}</option>)}
      </select></label>
      <label>Table or collection<select value={source} onChange={(event) => setSource(event.target.value)} required>
        <option value="">Choose an entity</option>{schema.data?.entities.map(({ name }) => <option key={name}>{name}</option>)}
      </select></label>
      <label className="span-two">Formula<small>Use field names, numeric constants, parentheses, and the +, −, ×, and ÷ operators (written +, -, *, and /). Each field is summed before the formula is evaluated.</small><input name="formula" required maxLength={500} placeholder="(revenue - cost) / revenue * 100" /></label>
      <label>Unit<input name="unit" required maxLength={30} placeholder="Percent" /></label>
      <label>Aliases<input name="aliases" placeholder="Margin, net profit margin" /></label>
    </div>
    {schema.isError && <Failure error={schema.error} />}
    {create.isError && <Failure error={create.error} />}
    <div className="form-actions"><Button variant="ghost" onClick={close}>Cancel</Button><Button type="submit" disabled={create.isPending || !source}>Save metric</Button></div>
  </form>
}

function RemoveItem({ path, keyName, title }: { path: string; keyName: string; title: string }) {
  const cache = useQueryClient()
  const [confirm, setConfirm] = useState(false)
  const remove = useMutation({
    mutationFn: () => api<void>(path, json('DELETE')),
    onSuccess: () => { void cache.invalidateQueries({ queryKey: [keyName] }) },
  })
  return <div>
    {confirm ? <div className="row-actions"><Button size="sm" variant="danger" disabled={remove.isPending} onClick={() => remove.mutate()}>Remove</Button><Button variant="ghost" size="sm" onClick={() => setConfirm(false)}>Cancel</Button></div>
      : <Button size="icon" variant="ghost" aria-label={'Remove ' + title} onClick={() => setConfirm(true)}><Trash2 size={17} /></Button>}
    {remove.isError && <Failure error={remove.error} />}
  </div>
}

function MetricCard({ metric, admin }: { metric: Metric; admin: boolean }) {
  const evaluate = useMutation({
    mutationFn: () => api<{ value: number | string | null; unit: string }>('/business-metrics/' + metric.id + '/evaluate', json('POST')),
  })
  return <article className="list-item">
    <div><h3>{metric.displayName}</h3><p><code>{metric.formula}</code> · {metric.source} · {metric.unit}</p>
      {!!metric.aliases.length && <p className="muted">{metric.aliases.join(', ')}</p>}
      {evaluate.isError && <Failure error={evaluate.error} />}
      {evaluate.data && <p role="status">{evaluate.data.value === null ? 'No value available' : String(evaluate.data.value) + ' ' + evaluate.data.unit}</p>}
    </div>
    <div className="row-actions"><Button size="sm" variant="outline" disabled={evaluate.isPending} onClick={() => evaluate.mutate()}><Calculator size={15} /> Evaluate</Button>
      {admin && <RemoveItem title={metric.displayName} path={'/business-metrics/' + metric.id} keyName="business-metrics" />}</div>
  </article>
}

export default function GlossaryPage() {
  const admin = useWorkspace((state) => isWorkspaceAdmin(state.session?.user))
  const [kind, setKind] = useState<'terms' | 'metrics'>('terms')
  const [open, setOpen] = useState(false)
  const terms = useQuery({ queryKey: ['glossary'], enabled: kind === 'terms', queryFn: ({ signal }) => api<Term[]>('/glossary', { signal }) })
  const metrics = useQuery({ queryKey: ['business-metrics'], enabled: kind === 'metrics', queryFn: ({ signal }) => api<Metric[]>('/business-metrics', { signal }) })
  const query = kind === 'terms' ? terms : metrics
  return <main className="page-content">
    <PageHeading title="Business glossary" description="Define the terms and calculations DataTalk AI should use for analysis."
      action={admin && <Button onClick={() => setOpen(true)}><Plus size={17} />{kind === 'terms' ? 'Add a term' : 'Add a metric'}</Button>} />
    <div className="row-actions">
      <Button variant={kind === 'terms' ? 'default' : 'outline'} aria-pressed={kind === 'terms'} onClick={() => { setKind('terms'); setOpen(false) }}>Terms</Button>
      <Button variant={kind === 'metrics' ? 'default' : 'outline'} aria-pressed={kind === 'metrics'} onClick={() => { setKind('metrics'); setOpen(false) }}>Metrics</Button>
    </div>
    {open && (kind === 'terms' ? <TermForm close={() => setOpen(false)} /> : <MetricForm close={() => setOpen(false)} />)}
    {query.isPending && <Loading />}
    {query.isError && <Failure error={query.error} />}
    {query.data?.length === 0 && !open && <EmptyState icon={kind === 'terms' ? BookOpen : Calculator} title={kind === 'terms' ? 'No business terms yet' : 'No business metrics yet'} />}
    {!!query.data?.length && <div className="list-panel">
      {kind === 'terms' ? terms.data?.map((term) => <article className="list-item" key={term.id}><div><h3>{term.name}</h3><p>{term.definition}</p></div>
        {admin && <RemoveItem path={'/glossary/' + term.id} title={term.name} keyName="glossary" />}</article>)
        : metrics.data?.map((metric) => <MetricCard key={metric.id} metric={metric} admin={admin} />)}
    </div>}
  </main>
}
