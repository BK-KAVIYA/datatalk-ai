import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Bookmark, CodeXml, LayoutGrid } from 'lucide-react'
import { lazy, Suspense, useId, useState } from 'react'
import ReactMarkdown, { type Components } from 'react-markdown'
import { Failure, Loading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { ExportActions } from '@/features/reports/exports'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import type { AnalyticsResult, Dashboard } from '@/types/api'
import { DataTable } from './data-table'

const Plot = lazy(() => import('./plot'))
const ErDiagram = lazy(() => import('./er-diagram').then((module) => ({ default: module.ErDiagram })))

type HastNode = { type: string; tagName?: string; value?: string; properties?: { className?: unknown }; children?: HastNode[] }

/** Renders ```datatalk-erd fences as an ER diagram and leaves every other code block as plain text. */
const markdownComponents: Components = {
  pre({ node, children }) {
    const code = (node as HastNode | undefined)?.children?.[0]
    const classes = code?.properties?.className
    if (code?.tagName === 'code' && Array.isArray(classes) && classes.includes('language-datatalk-erd')) {
      const source = (code.children ?? []).map((child) => child.value ?? '').join('')
      return <Suspense fallback={<Loading label="Drawing the diagram…" />}><ErDiagram source={source} /></Suspense>
    }
    return <pre>{children}</pre>
  },
}
const QueryCode = lazy(() => import('./query-code'))
const tabs = ['Insights', 'Chart', 'Data table', 'Query', 'Execution details'] as const

export function AnswerText({ content }: { content: string }) {
  return <div className="answer-text"><ReactMarkdown skipHtml disallowedElements={['img', 'a']} unwrapDisallowed components={markdownComponents}>{content}</ReactMarkdown></div>
}

function PinQuery({ queryId }: { queryId: string }) {
  const [open, setOpen] = useState(false)
  const [dashboardId, setDashboardId] = useState('')
  const cache = useQueryClient()
  const dashboards = useQuery({ queryKey: ['dashboards'], enabled: open, queryFn: ({ signal }) => api<Dashboard[]>('/dashboards', { signal }) })
  const pin = useMutation({
    mutationFn: () => api<Dashboard>('/dashboards/' + dashboardId + '/widgets', json('POST', { queryId })),
    onSuccess: () => {
      void cache.invalidateQueries({ queryKey: ['dashboards'] })
      setOpen(false)
    },
  })
  return <div>
    <Button variant="outline" size="sm" aria-expanded={open} onClick={() => setOpen(!open)}><LayoutGrid size={15} />{pin.isSuccess ? 'Added to dashboard' : 'Add to dashboard'}</Button>
    {open && <div className="pin-menu">
      {dashboards.isPending && <Loading />}
      {dashboards.isError && <Failure error={dashboards.error} />}
      {dashboards.data?.length === 0 && <p className="muted">Create a dashboard before adding a chart.</p>}
      {!!dashboards.data?.length && <div className="row-actions">
        <select aria-label="Destination dashboard" value={dashboardId} onChange={(event) => setDashboardId(event.target.value)}>
          <option value="">Select a dashboard</option>{dashboards.data.map((dashboard) => <option key={dashboard.id} value={dashboard.id}>{dashboard.title}</option>)}
        </select>
        <Button size="sm" disabled={!dashboardId || pin.isPending} onClick={() => pin.mutate()}>Add</Button>
      </div>}
      {pin.isError && <Failure error={pin.error} />}
    </div>}
  </div>
}

export function QueryOutput({ analysis, queryId = analysis.queryId }: { analysis: AnalyticsResult; queryId?: string }) {
  const [tab, setTab] = useState<typeof tabs[number]>('Insights')
  const uid = useId()
  const cache = useQueryClient()
  const allowed = useWorkspace((state) => state.session?.user.role !== 'VIEWER')
  const save = useMutation({
    mutationFn: () => api('/queries/' + queryId + '/save', json('POST', {})),
    onSuccess: () => { void cache.invalidateQueries({ queryKey: ['saved-queries'] }) },
  })
  if (!analysis.result) return <AnswerText content={analysis.summary} />

  return <section className="result-card">
    <div className="result-tabs" role="tablist" aria-label="Query result">
      {tabs.map((name, index) => <button key={name} type="button" role="tab" id={uid + '-tab-' + index} aria-controls={uid + '-panel'} aria-selected={name === tab}
        onKeyDown={(event) => {
          const offset = event.key === 'ArrowRight' ? 1 : event.key === 'ArrowLeft' ? -1 : 0
          if (!offset) return
          event.preventDefault()
          const next = (index + offset + tabs.length) % tabs.length
          setTab(tabs[next])
          document.getElementById(uid + '-tab-' + next)?.focus()
        }} tabIndex={name === tab ? 0 : -1} onClick={() => setTab(name)}>{name}</button>)}
    </div>
    <div className="result-content" role="tabpanel" id={uid + '-panel'} aria-labelledby={uid + '-tab-' + tabs.indexOf(tab)}>
      {tab === 'Insights' && <AnswerText content={analysis.summary} />}
      {tab === 'Chart' && <Suspense fallback={<Loading label="Loading chart…" />}><Plot result={analysis.result} chart={analysis.chart} title="Query result chart" /></Suspense>}
      {tab === 'Data table' && <DataTable result={analysis.result} />}
      {tab === 'Query' && <Suspense fallback={<Loading label="Loading query editor…" />}>
        <div className="query-block"><h3><CodeXml size={17} /> Generated query</h3><QueryCode value={analysis.result.nativeQuery} language={analysis.result.nativeQuery.trimStart().startsWith('[') || analysis.result.nativeQuery.trimStart().startsWith('{') ? 'plaintext' : 'sql'} /></div>
        {analysis.query && <div className="query-block"><h3>Universal query plan</h3><QueryCode value={JSON.stringify(analysis.query, null, 2)} language="plaintext" /></div>}
      </Suspense>}
      {tab === 'Execution details' && <dl className="details-grid">
        <div><dt>Model</dt><dd>{analysis.model}</dd></div>
        <div><dt>Total time</dt><dd>{analysis.durationMs.toLocaleString()} ms</dd></div>
        <div><dt>Database time</dt><dd>{analysis.result.durationMs.toLocaleString()} ms</dd></div>
        <div><dt>Returned rows</dt><dd>{analysis.result.rows.length.toLocaleString()}{analysis.result.truncated ? ' · Limit reached' : ''}</dd></div>
        <div><dt>Planning attempts</dt><dd>{analysis.attempts}</dd></div>
        <div><dt>Input / output tokens</dt><dd>{analysis.promptTokens ?? '—'} / {analysis.completionTokens ?? '—'}</dd></div>
      </dl>}
    </div>
    {queryId && allowed && <div className="result-actions">
      <Button variant="outline" size="sm" onClick={() => save.mutate()} disabled={save.isPending || save.isSuccess}><Bookmark size={15} />{save.isSuccess ? 'Saved' : 'Save query'}</Button>
      <PinQuery queryId={queryId} />
      <ExportActions queryId={queryId} />
      {save.isError && <Failure error={save.error} />}
    </div>}
  </section>
}
