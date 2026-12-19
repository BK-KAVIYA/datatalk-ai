import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Activity, BarChart3, CalendarRange, Copy, Database, Layers, PanelRightClose, PanelRightOpen, Pencil, RotateCcw, Send, Sparkles, Square, Trash2 } from 'lucide-react'
import { useEffect, useRef, useState, type FormEvent } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { Brand, Failure, Loading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { AnswerText, QueryOutput } from '@/features/visualization/query-output'
import { useConnections, useConversation, useSchema } from '@/hooks/data'
import { ApiError, api, apiResponse, json } from '@/services/api'
import { readEvents } from '@/services/sse'
import { useWorkspace } from '@/stores/workspace'
import type { AnalyticsResult, Conversation, Me, Message } from '@/types/api'

const prompts = [
  { icon: Database, title: 'Explore my database', question: 'Which entities are available in this database?' },
  { icon: BarChart3, title: 'Find the top performers', question: 'Show the top five product categories by total revenue.' },
  { icon: CalendarRange, title: 'Look for trends', question: 'Show monthly revenue for this year.' },
  { icon: Layers, title: 'Summarize a dataset', question: 'How many customer records are in the database?' },
]

interface ActiveRequest {
  id: string
  abort: AbortController
}

interface PendingAnswer {
  question: string
  status: string
  summary: string
}

function HistoricMessage({ message }: { message: Message }) {
  const cache = useQueryClient()
  const analysis = message.queryId ? cache.getQueryData<AnalyticsResult>(['transient-result', message.queryId]) : undefined
  const [copyLabel, setCopyLabel] = useState('Copy response')
  if (message.role.toLowerCase() === 'user') return <div className="user-message">{message.content}</div>

  async function copy() {
    try {
      await navigator.clipboard.writeText(message.content)
      setCopyLabel('Copied')
    } catch {
      setCopyLabel('Copy unavailable')
    }
  }

  return <article className="assistant-message">
    <div className="assistant-label"><Brand iconOnly /><strong>DataTalk AI</strong><Button aria-label={copyLabel} title={copyLabel} size="icon" variant="ghost" onClick={() => void copy()}><Copy size={15} /></Button></div>
    {analysis ? <QueryOutput analysis={analysis} queryId={message.queryId} /> : <AnswerText content={message.content} />}
    {!analysis && message.queryId && <Button asChild variant="outline" size="sm"><Link to={'/history?query=' + encodeURIComponent(message.queryId)}>View query details</Link></Button>}
  </article>
}

function SchemaPanel({ connectionId, close }: { connectionId: string; close: () => void }) {
  const schema = useSchema(connectionId || undefined)
  return <aside className="schema-panel" aria-label="Data source details">
    <div className="panel-heading"><h2>Data source</h2><Button variant="ghost" size="icon" aria-label="Close data source panel" onClick={close}><PanelRightClose size={17} /></Button></div>
    {!connectionId && <p className="muted">Select a database to see its schema.</p>}
    {connectionId && schema.isPending && <Loading label="Discovering schema…" />}
    {schema.isError && <Failure error={schema.error} />}
    {schema.data?.entities.map((entity) => <details key={entity.name} className="schema-item"><summary>{entity.name}<small>{entity.fields.length} fields</small></summary>
      <ul>{entity.fields.map((field) => <li key={field.name}>{field.name}<small>{field.dataType}</small></li>)}</ul>
    </details>)}
    {schema.data?.entities.length === 0 && <p className="muted">No accessible tables or collections.</p>}
    {connectionId && <Link className="text-link" to="/schema">Open schema explorer</Link>}
  </aside>
}

function AnalyticsChat({ id }: { id?: string }) {
  const cache = useQueryClient()
  const navigate = useNavigate()
  const [tempId, setTempId] = useState<string>()
  const conversation = useConversation(id ?? tempId)
  const connections = useConnections()
  const connectionId = useWorkspace((state) => state.connectionId)
  const setConnectionId = useWorkspace((state) => state.setConnectionId)
  const model = useWorkspace((state) => state.model)
  const setModel = useWorkspace((state) => state.setModel)
  const [draft, setDraft] = useState('')
  const [pending, setPending] = useState<PendingAnswer | null>(null)
  const [error, setError] = useState<unknown>(null)
  const [retryQuestion, setRetryQuestion] = useState('')
  const [cancelled, setCancelled] = useState(false)
  const [panelOpen, setPanelOpen] = useState(false)
  const [renaming, setRenaming] = useState(false)
  const [title, setTitle] = useState('')
  const [confirmDelete, setConfirmDelete] = useState(false)
  const [localClarifications, setLocalClarifications] = useState<Message[]>([])
  const active = useRef<ActiveRequest | null>(null)
  const textarea = useRef<HTMLTextAreaElement>(null)
  const scrollTarget = useRef<HTMLDivElement>(null)
  const loadedId = useRef<string | undefined>(undefined)
  const database = connections.data?.find((item) => item.id === connectionId && item.enabled)

  useEffect(() => {
    const saved = conversation.data
    if (!id || !saved || loadedId.current === saved.id) return
    loadedId.current = saved.id
    if (saved.connectionId) setConnectionId(saved.connectionId)
    if (saved.model) setModel(saved.model)
  }, [conversation.data, id, setConnectionId, setModel])

  useEffect(() => () => {
    if (!active.current) return
    active.current.abort.abort()
    void api('/chat/' + active.current.id + '/cancel', json('POST')).catch(() => undefined)
  }, [])

  useEffect(() => {
    if (pending?.question || conversation.data?.messages?.length) scrollTarget.current?.scrollIntoView({ block: 'end' })
  }, [pending?.question, conversation.data?.messages?.length])

  const rename = useMutation({
    mutationFn: () => api<Conversation>('/conversations/' + id, json('PUT', { title: title.trim() })),
    onSuccess: (updated) => {
      cache.setQueryData(['conversation', id], (old: Conversation | undefined) => ({ ...old, ...updated, messages: updated.messages ?? old?.messages }))
      void cache.invalidateQueries({ queryKey: ['conversations'] })
      setRenaming(false)
    },
  })
  const remove = useMutation({
    mutationFn: () => api<void>('/conversations/' + id, json('DELETE')),
    onSuccess: () => {
      cache.removeQueries({ queryKey: ['conversation', id] })
      void cache.invalidateQueries({ queryKey: ['conversations'] })
      navigate('/', { replace: true })
    },
  })

  const me = useQuery({ queryKey: ['me'], queryFn: ({ signal }) => api<Me>('/auth/me', { signal }) })

  async function ask(question: string) {
    const value = question.trim()
    if (!value || !database || active.current) return
    const request = { id: crypto.randomUUID(), abort: new AbortController() }
    active.current = request
    setPending({ question: value, status: 'Understanding your question…', summary: '' })
    setRetryQuestion(value)
    setError(null)
    setCancelled(false)
    setDraft('')
    let currentId = id ?? tempId

    try {
      if (!currentId) {
        const created = await api<Conversation>('/conversations', {
          ...json('POST', { title: value.slice(0, 100), connectionId, model: model || undefined }), signal: request.abort.signal,
        })
        currentId = created.id
        cache.setQueryData(['conversation', currentId], created)
        setTempId(currentId)
        void cache.invalidateQueries({ queryKey: ['conversations'] })
      }

      const response = await apiResponse('/chat/stream', {
        ...json('POST', { conversationId: currentId, connectionId, question: value, model: model || undefined, requestId: request.id }),
        headers: { Accept: 'text/event-stream' },
        signal: request.abort.signal,
      })
      if (!response.body) throw new Error('No response stream was received.')

      let outcome: AnalyticsResult | undefined
      await readEvents(response.body, ({ event, data }) => {
        const message = JSON.parse(data)
        if (event === 'progress') {
          setPending((state) => state && {
            ...state,
            status: message.message || state.status,
            summary: state.summary + (message.delta || ''),
          })
        }
        if (event === 'result') outcome = message as AnalyticsResult
        if (event === 'failure') throw new ApiError(message.message || 'Analytics request failed.', 400, message.code)
      })
      if (!outcome) throw new Error('The analytics request ended before a result arrived.')
      const result: AnalyticsResult = outcome
      if (result.queryId) cache.setQueryData(['transient-result', result.queryId], result)

      await cache.invalidateQueries({ queryKey: ['conversation', currentId] })
      const updated = cache.getQueryData<Conversation>(['conversation', currentId])
      const assistantMessage = updated?.messages?.at(-1)
      if (result.queryId && !updated?.messages?.some((message) => message.queryId === result.queryId)) {
        cache.setQueryData(['conversation', currentId], (current: Conversation | undefined) => current && {
          ...current,
          messages: [...current.messages ?? [], { role: 'USER', content: value }, { role: 'ASSISTANT', content: result.summary, queryId: result.queryId }],
        })
      } else if (!result.queryId && assistantMessage?.content !== result.summary) {
        cache.setQueryData(['conversation', currentId], (current: Conversation | undefined) => current && {
          ...current,
          messages: [...current.messages ?? [], { role: 'USER', content: value }, { role: 'ASSISTANT', content: result.summary }],
        })
        if (!updated) setLocalClarifications((messages) => [...messages, { role: 'USER', content: value }, { role: 'ASSISTANT', content: result.summary }])
      }
      void cache.invalidateQueries({ queryKey: ['conversations'] })
      void cache.invalidateQueries({ queryKey: ['query-history'] })
      if (!id) navigate('/chat/' + currentId, { replace: true })
    } catch (exception) {
      if (!request.abort.signal.aborted) setError(exception)
    } finally {
      void cache.invalidateQueries({ queryKey: ['me'] })
      if (active.current === request) {
        active.current = null
        setPending(null)
      }
    }
  }

  function cancel() {
    const request = active.current
    if (!request) return
    request.abort.abort()
    setCancelled(true)
    void api('/chat/' + request.id + '/cancel', json('POST')).catch(() => undefined)
  }

  function submit(event: FormEvent) {
    event.preventDefault()
    void ask(draft)
  }

  const messages = conversation.data?.messages ?? localClarifications

  return <main className="chat-workspace">
    <section className="chat-column" aria-label="Conversational analytics">
      <div className="chat-heading">
        {renaming ? <form className="row-actions" onSubmit={(event) => { event.preventDefault(); if (title.trim()) rename.mutate() }}>
          <input autoFocus aria-label="Conversation name" value={title} maxLength={120} onChange={(event) => setTitle(event.target.value)} />
          <Button size="sm" type="submit" disabled={rename.isPending}>Save</Button><Button size="sm" variant="ghost" onClick={() => setRenaming(false)}>Cancel</Button>
        </form> : <h1>{conversation.data?.title || 'Analytics workspace'}</h1>}
        <div className="row-actions">
          {me.data && me.data.usage.dailyLimit > 0 && <span className="muted usage-indicator">{me.data.usage.questionsToday} of {me.data.usage.dailyLimit} questions today</span>}
          {id && !renaming && !pending && <>
            <Button variant="ghost" size="icon" aria-label="Rename conversation" title="Rename conversation" onClick={() => { setTitle(conversation.data?.title ?? ''); setRenaming(true) }}><Pencil size={16} /></Button>
            <Button variant="ghost" size="icon" aria-label="Delete conversation" title="Delete conversation" onClick={() => setConfirmDelete(!confirmDelete)}><Trash2 size={16} /></Button>
          </>}
          <Button variant="ghost" size="icon" aria-label={panelOpen ? 'Hide data source panel' : 'Show data source panel'} aria-expanded={panelOpen} onClick={() => setPanelOpen(!panelOpen)}>
            {panelOpen ? <PanelRightClose size={18} /> : <PanelRightOpen size={18} />}
          </Button>
        </div>
      </div>

      <div className="chat-scroll">
        {confirmDelete && <div className="inline-confirm"><span>Delete this conversation?</span>
          <Button size="sm" variant="danger" disabled={remove.isPending} onClick={() => remove.mutate()}>Delete</Button>
          <Button size="sm" variant="ghost" onClick={() => setConfirmDelete(false)}>Cancel</Button>
        </div>}
        {rename.isError && <Failure error={rename.error} />}
        {remove.isError && <Failure error={remove.error} />}
        {id && conversation.isPending && <Loading label="Loading conversation…" />}
        {id && conversation.isError && <Failure error={conversation.error} />}
        {!messages.length && !pending && !error && !cancelled && (!id || conversation.isSuccess) && <section className="chat-welcome">
          <span className="welcome-icon"><Sparkles size={29} strokeWidth={1.7} aria-hidden /></span>
          <h2>Talk to your data.</h2>
          <p>Ask a question, explore the results, and see how each answer was calculated.</p>
          {!database && <Button asChild variant="outline"><Link to="/connections"><Database size={16} />Set up a database connection</Link></Button>}
          <div className="prompt-grid">
            {prompts.map(({ icon: Icon, title, question }) => <button key={title} className="prompt-card" onClick={() => { setDraft(question); textarea.current?.focus() }}>
              <span className="prompt-icon"><Icon size={17} aria-hidden /></span><span><strong>{title}</strong><small>{question}</small></span>
            </button>)}
          </div>
        </section>}
        <div className="chat-transcript">
          {messages.map((message, index) => <HistoricMessage key={message.queryId ?? index} message={message} />)}
          {pending && <>
            <div className="user-message">{pending.question}</div>
            <div className="assistant-message">
              <div className="assistant-label"><Brand iconOnly /><strong>DataTalk AI</strong></div>
              <div className="progress-pill" role="status"><Activity size={17} aria-hidden /><span>{pending.status}</span></div>
              {pending.summary && <AnswerText content={pending.summary} />}
            </div>
          </>}
          {error != null && <Failure error={error} />}
          {cancelled && <p role="status" className="muted">Request cancelled.</p>}
          {(error != null || cancelled) && <Button variant="outline" size="sm" disabled={!database || !!pending} onClick={() => void ask(retryQuestion)}><RotateCcw size={15} /> Retry question</Button>}
          <div ref={scrollTarget} />
        </div>
      </div>
      <div className="composer-wrap">
        <form className="composer" onSubmit={submit}>
          <textarea ref={textarea} placeholder={database ? 'Ask a question about your data…' : 'Connect a database to start asking questions…'} aria-label="Ask a question" rows={2}
            value={draft} maxLength={2000} onChange={(event) => setDraft(event.target.value)} onKeyDown={(event) => {
              if (event.key !== 'Enter' || event.shiftKey || event.nativeEvent.isComposing) return
              event.preventDefault()
              void ask(draft)
            }} />
          <div className="composer-footer">
            <span>{database ? <><Database size={14} />{database.name}</> : 'No database selected'}</span>
            {pending ? <Button aria-label="Stop request" onClick={cancel}><Square size={13} fill="currentColor" /> Stop</Button>
              : <Button type="submit" aria-label="Send question" disabled={!database || !draft.trim()}><Send size={16} /> Ask</Button>}
          </div>
        </form>
      </div>
    </section>
    {panelOpen && <SchemaPanel connectionId={connectionId} close={() => setPanelOpen(false)} />}
  </main>
}

export default function ChatPage() {
  const { id } = useParams()
  return <AnalyticsChat key={id ?? 'new'} id={id} />
}
