import { useMutation, useQueryClient } from '@tanstack/react-query'
import { Cpu, FlaskConical, RefreshCw } from 'lucide-react'
import { EmptyState, Failure, Loading, PageHeading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { useModels } from '@/hooks/data'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import type { Model } from '@/types/api'
import { isPlatformAdmin } from '@/types/api'

function ModelCard({ model }: { model: Model }) {
  const admin = useWorkspace((state) => isPlatformAdmin(state.session?.user))
  const selected = useWorkspace((state) => state.model)
  const select = useWorkspace((state) => state.setModel)
  const test = useMutation({
    mutationFn: () => api<{ ok: boolean; message: string; durationMs: number }>('/models/' + encodeURIComponent(model.id) + '/test', json('POST')),
  })
  return <article className="connection-card">
    <div className="card-heading"><span className="feature-icon"><Cpu size={21} /></span>{model.isDefault && <span className="small-tag">Default model</span>}</div>
    <h2>{model.name}</h2>
    <p className="muted">Ollama{model.enabled === false ? ' · Disabled' : ''}</p>
    {model.baseUrl && <code className="model-url">{model.baseUrl}</code>}
    <div className="row-actions">
      <Button size="sm" variant="outline" onClick={() => select(model.name)} disabled={model.enabled === false || selected === model.name}>{selected === model.name ? 'In use' : 'Use model'}</Button>
      {admin && <Button size="sm" variant="ghost" onClick={() => test.mutate()} disabled={test.isPending}><FlaskConical size={16} />{test.isPending ? 'Testing…' : 'Test model'}</Button>}
    </div>
    {test.isError && <Failure error={test.error} />}
    {test.data && (!test.data.ok
      ? <Failure error={test.data.message ?? 'The model is unavailable.'} />
      : <p className="success-message" role="status">{test.data.message} {test.data.durationMs} ms.</p>)}
  </article>
}

export default function ModelsPage() {
  const models = useModels()
  const cache = useQueryClient()
  return <main className="page-content">
    <PageHeading title="AI models" description="Choose a model hosted on your configured Ollama server."
      action={<Button variant="outline" onClick={() => void cache.invalidateQueries({ queryKey: ['models'] })} disabled={models.isFetching}><RefreshCw size={16} /> Refresh models</Button>} />
    {models.isPending && <Loading label="Discovering Ollama models…" />}
    {models.isError && <Failure error={models.error} />}
    {models.data?.length === 0 && <EmptyState icon={Cpu} title="No models available" description="Configure an Ollama server with an installed model." />}
    {!!models.data?.length && <div className="card-grid">{models.data.map((model) => <ModelCard key={model.id} model={model} />)}</div>}
  </main>
}
