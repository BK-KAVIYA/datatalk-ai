import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Grip, LayoutGrid, Link2, Plus, RefreshCw, Trash2 } from 'lucide-react'
import { lazy, Suspense, useEffect, useRef, useState } from 'react'
import GridLayout, { type Layout } from 'react-grid-layout/legacy'
import 'react-grid-layout/css/styles.css'
import { Link } from 'react-router-dom'
import { EmptyState, Failure, Loading, PageHeading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import type { ChartSpec, Dashboard, QueryResult, SavedQuery, Widget } from '@/types/api'

const Plot = lazy(() => import('@/features/visualization/plot'))

function DashboardWidget({ dashboardId, widget, edit, onRemove }: { dashboardId: string; widget: Widget; edit: boolean; onRemove: () => void }) {
  const data = useQuery({
    queryKey: ['widget', dashboardId, widget.id],
    queryFn: ({ signal }) => api<{ result: QueryResult; chart?: ChartSpec }>('/dashboards/' + dashboardId + '/widgets/' + widget.id + '/refresh', { ...json('POST'), signal }),
    retry: false,
    refetchOnWindowFocus: false,
  })
  return <div className="dashboard-widget">
    <div className="widget-heading">
      <h3 className={edit ? 'widget-handle' : ''}>{edit && <Grip size={16} aria-hidden />}{widget.title}</h3>
      <div className="row-actions">
        {edit ? <Button size="icon" variant="ghost" aria-label={'Remove ' + widget.title} onClick={onRemove}><Trash2 size={16} /></Button> : <>
          <Button asChild size="icon" variant="ghost" aria-label={'Open query for ' + widget.title}><Link to={'/history?query=' + encodeURIComponent(widget.queryId)}><Link2 size={16} /></Link></Button>
          <Button size="icon" variant="ghost" aria-label={'Refresh ' + widget.title} disabled={data.isFetching} onClick={() => void data.refetch()}><RefreshCw size={16} /></Button>
        </>}
      </div>
    </div>
    {data.isPending && <Loading label="Refreshing data…" />}
    {data.isError && <Failure error={data.error} />}
    {data.data && <Suspense fallback={<Loading label="Loading chart…" />}><Plot result={data.data.result} chart={data.data.chart ?? widget.chart} title={widget.title + ' chart'} controls={false} /></Suspense>}
  </div>
}

function DashboardView({ dashboard, manage, select }: { dashboard: Dashboard; manage: boolean; select: () => void }) {
  const cache = useQueryClient()
  const [edit, setEdit] = useState<Dashboard | null>(null)
  const [deleting, setDeleting] = useState(false)
  const [selectedQuery, setSelectedQuery] = useState('')
  const [width, setWidth] = useState(0)
  const container = useRef<HTMLDivElement>(null)
  const saved = useQuery({ queryKey: ['saved-queries', 'dashboard-menu'], enabled: manage && !edit, queryFn: ({ signal }) => api<SavedQuery[]>('/saved-queries', { signal }) })
  const updateCache = () => { void cache.invalidateQueries({ queryKey: ['dashboards'] }) }
  const save = useMutation({
    mutationFn: (input: Dashboard) => api<Dashboard>('/dashboards/' + dashboard.id, json('PUT', { title: input.title.trim(), widgets: input.widgets })),
    onSuccess: () => { updateCache(); setEdit(null) },
  })
  const add = useMutation({
    mutationFn: () => api<Dashboard>('/dashboards/' + dashboard.id + '/widgets', json('POST', { queryId: selectedQuery })),
    onSuccess: () => { updateCache(); setSelectedQuery('') },
  })
  const remove = useMutation({
    mutationFn: () => api<void>('/dashboards/' + dashboard.id, json('DELETE')),
    onSuccess: () => { updateCache(); select() },
  })

  useEffect(() => {
    if (!container.current) return
    const observer = new ResizeObserver(([entry]) => setWidth(Math.floor(entry.contentRect.width)))
    observer.observe(container.current)
    return () => observer.disconnect()
  }, [])

  function updateLayout(layout: Layout) {
    setEdit((current) => current && ({
      ...current,
      widgets: current.widgets.map((widget) => {
        const item = layout.find(({ i }) => i === widget.id)
        return item ? { ...widget, x: item.x, y: item.y, w: item.w, h: item.h } : widget
      }),
    }))
  }

  const widgets = (edit ?? dashboard).widgets
  const layout = widgets.map(({ id, x, y, w, h }) => ({ i: id, x, y, w, h, minW: 3, minH: 4 }))
  return <section className="dashboard-view">
    <div className="card-heading">
      {edit ? <input aria-label="Dashboard title" value={edit.title} maxLength={120} onChange={(event) => setEdit({ ...edit, title: event.target.value })} /> : <h2>{dashboard.title}</h2>}
      {manage && <div className="row-actions">
        {edit ? <><Button variant="ghost" disabled={save.isPending} onClick={() => setEdit(null)}>Cancel</Button><Button disabled={save.isPending || !edit.title.trim()} onClick={() => save.mutate(edit)}>Save layout</Button></>
          : <><Button variant="outline" onClick={() => setEdit(dashboard)}>Edit dashboard</Button><Button size="icon" variant="ghost" aria-label="Delete dashboard" onClick={() => setDeleting(!deleting)}><Trash2 size={17} /></Button></>}
      </div>}
    </div>
    {deleting && <div className="inline-confirm"><span>Delete this dashboard?</span><Button size="sm" variant="danger" disabled={remove.isPending} onClick={() => remove.mutate()}>Delete</Button><Button size="sm" variant="ghost" onClick={() => setDeleting(false)}>Cancel</Button></div>}
    {save.isError && <Failure error={save.error} />}
    {remove.isError && <Failure error={remove.error} />}
    {add.isError && <Failure error={add.error} />}
    {manage && !edit && !!saved.data?.length && <div className="row-actions">
      <select aria-label="Saved query to add" value={selectedQuery} onChange={(event) => setSelectedQuery(event.target.value)}><option value="">Select a saved query</option>{saved.data.map(({ id, queryId, title }) => <option key={id} value={queryId}>{title}</option>)}</select>
      <Button size="sm" variant="outline" disabled={!selectedQuery || add.isPending} onClick={() => add.mutate()}><Plus size={15} /> Add widget</Button>
    </div>}
    <div className="widget-grid" ref={container}>
      {!widgets.length && <EmptyState icon={LayoutGrid} title="No widgets yet" description="Add a saved query here or send a chart from an analytics result." />}
      {width > 600 && !!widgets.length && <GridLayout width={width} cols={12} rowHeight={32} layout={layout} isDraggable={!!edit} isResizable={!!edit} draggableHandle=".widget-handle"
        onDragStop={updateLayout} onResizeStop={updateLayout} containerPadding={[0, 0]} margin={[14, 14]}>
        {widgets.map((widget) => <div key={widget.id}><DashboardWidget dashboardId={dashboard.id} widget={widget} edit={!!edit}
          onRemove={() => setEdit((current) => current && { ...current, widgets: current.widgets.filter(({ id }) => id !== widget.id) })} /></div>)}
      </GridLayout>}
      {width > 0 && width <= 600 && widgets.map((widget) => <DashboardWidget key={widget.id} dashboardId={dashboard.id} widget={widget} edit={!!edit}
        onRemove={() => setEdit((current) => current && { ...current, widgets: current.widgets.filter(({ id }) => id !== widget.id) })} />)}
    </div>
  </section>
}

export default function DashboardsPage() {
  const cache = useQueryClient()
  const manage = useWorkspace((state) => state.session?.user.role !== 'VIEWER')
  const dashboards = useQuery({ queryKey: ['dashboards'], queryFn: ({ signal }) => api<Dashboard[]>('/dashboards', { signal }) })
  const [selected, setSelected] = useState('')
  const [creating, setCreating] = useState(false)
  const [title, setTitle] = useState('')
  const current = dashboards.data?.find((dashboard) => dashboard.id === selected) ?? dashboards.data?.[0]
  const add = useMutation({
    mutationFn: () => api<Dashboard>('/dashboards', json('POST', { title: title.trim() })),
    onSuccess: (dashboard) => {
      void cache.invalidateQueries({ queryKey: ['dashboards'] })
      setSelected(dashboard.id)
      setCreating(false)
      setTitle('')
    },
  })

  return <main className="page-content">
    <PageHeading title="Dashboards" description="Arrange interactive views of your saved database queries." action={manage && <Button onClick={() => setCreating(true)}><Plus size={17} /> New dashboard</Button>} />
    {creating && <form className="form-card" onSubmit={(event) => { event.preventDefault(); if (title.trim()) add.mutate() }}>
      <label>Dashboard title<input autoFocus value={title} onChange={(event) => setTitle(event.target.value)} maxLength={120} /></label>
      {add.isError && <Failure error={add.error} />}
      <div className="form-actions"><Button variant="ghost" disabled={add.isPending} onClick={() => setCreating(false)}>Cancel</Button><Button type="submit" disabled={add.isPending || !title.trim()}>Create dashboard</Button></div>
    </form>}
    {dashboards.isPending && <Loading label="Loading dashboards…" />}
    {dashboards.isError && <Failure error={dashboards.error} />}
    {dashboards.data?.length === 0 && !creating && <EmptyState icon={LayoutGrid} title="No dashboards yet" description="Create a dashboard to bring related queries together." />}
    {!!dashboards.data?.length && <div className="dashboard-selector">
      <select aria-label="Dashboard" value={current?.id ?? ''} onChange={(event) => setSelected(event.target.value)}>{dashboards.data.map((dashboard) => <option key={dashboard.id} value={dashboard.id}>{dashboard.title}</option>)}</select>
    </div>}
    {current && <DashboardView key={current.id} dashboard={current} manage={manage} select={() => setSelected('')} />}
  </main>
}
