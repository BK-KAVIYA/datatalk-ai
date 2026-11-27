import { zodResolver } from '@hookform/resolvers/zod'
import { useMutation, useQueryClient } from '@tanstack/react-query'
import { Database, Edit2, FlaskConical, Leaf, Plus, Trash2, X } from 'lucide-react'
import { useState } from 'react'
import { useForm } from 'react-hook-form'
import { Link } from 'react-router-dom'
import { z } from 'zod'
import { EmptyState, Failure, formatDate, Loading, PageHeading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { useConnections } from '@/hooks/data'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import type { Connection, ConnectionInput, DatabaseType } from '@/types/api'
import { isWorkspaceAdmin } from '@/types/api'

const integer = (minimum: number, maximum: number) => z.string().refine((value) => !value || (/^\d+$/.test(value) && Number(value) >= minimum && Number(value) <= maximum), 'Enter a whole number from ' + minimum + ' to ' + maximum + '.')
const connectionFields = z.object({
  name: z.string().trim().min(1, 'Enter a connection name.').max(120),
  type: z.enum(['MYSQL', 'MONGODB']),
  mode: z.enum(['string', 'host']),
  connectionString: z.string().trim(),
  host: z.string().trim(),
  port: integer(1, 65535),
  database: z.string().trim(),
  username: z.string().trim(),
  password: z.string(),
  authDatabase: z.string().trim(),
  tlsMode: z.string(),
  replicaSet: z.string().trim(),
  connectTimeoutSeconds: integer(1, 30),
  queryTimeoutSeconds: integer(1, 120),
  maxPoolSize: integer(1, 20),
  enabled: z.boolean(),
  allowedEntities: z.string(),
  excludedFields: z.string(),
})
type Fields = z.infer<typeof connectionFields>
type ConnectionTest = { ok: boolean; message?: string }
const connectionStringPattern = /^(mysql|jdbc:mysql|mongodb):\/\//i
const examples: Record<DatabaseType, string> = { MYSQL: 'mysql://reader@db.example.internal:3306/sales?ssl-mode=REQUIRED', MONGODB: 'mongodb://reader@db.example.internal:27017/sales?authSource=admin' }
const tlsModes: Record<DatabaseType, string[]> = { MYSQL: ['DISABLED', 'PREFERRED', 'REQUIRED', 'VERIFY_CA', 'VERIFY_IDENTITY'], MONGODB: ['DISABLED', 'REQUIRED', 'VERIFY_IDENTITY'] }

function list(value: string) {
  return value.split(/[,\n]/).map((item) => item.trim()).filter(Boolean)
}

function request(fields: Fields): ConnectionInput {
  const mongo = fields.type === 'MONGODB'
  return {
    name: fields.name, type: fields.type, database: fields.database, enabled: fields.enabled,
    allowedEntities: list(fields.allowedEntities), excludedFields: list(fields.excludedFields),
    // An empty string on an existing URI-based connection keeps its stored credential.
    ...(fields.mode === 'string' ? {
      connectionString: fields.connectionString || undefined,
      password: fields.password || undefined,
      tlsMode: fields.tlsMode || undefined,
    } : {
      host: fields.host,
      port: Number(fields.port) || (mongo ? 27017 : 3306),
      username: fields.username || undefined,
      password: fields.password || undefined,
      tlsMode: fields.tlsMode || undefined,
      authDatabase: mongo ? fields.authDatabase || undefined : undefined,
      replicaSet: mongo ? fields.replicaSet || undefined : undefined,
    }),
    connectTimeoutSeconds: Number(fields.connectTimeoutSeconds) || undefined,
    queryTimeoutSeconds: Number(fields.queryTimeoutSeconds) || undefined,
    maxPoolSize: Number(fields.maxPoolSize) || undefined,
  }
}

function defaults(existing?: Connection): Fields {
  return {
    name: existing?.name ?? '', type: existing?.type ?? 'MYSQL', mode: !existing || existing.uriConfigured ? 'string' : 'host', connectionString: '',
    host: existing?.host ?? '', port: existing?.port?.toString() ?? '', database: existing?.database ?? '',
    username: existing?.username ?? '', password: '', authDatabase: existing?.authDatabase ?? '',
    tlsMode: existing?.tlsMode ?? (!existing || existing.uriConfigured ? '' : 'REQUIRED'), replicaSet: existing?.replicaSet ?? '',
    connectTimeoutSeconds: existing?.connectTimeoutSeconds?.toString() ?? '', queryTimeoutSeconds: existing?.queryTimeoutSeconds?.toString() ?? '',
    maxPoolSize: existing?.maxPoolSize?.toString() ?? '', enabled: existing?.enabled ?? true,
    allowedEntities: existing?.allowedEntities?.join(', ') ?? '', excludedFields: existing?.excludedFields?.join(', ') ?? '',
  }
}

function ConnectionForm({ existing, onClose }: { existing?: Connection; onClose: () => void }) {
  const cache = useQueryClient()
  const [step, setStep] = useState(1)
  const [busy, setBusy] = useState<'save' | 'test' | null>(null)
  const [error, setError] = useState<unknown>(null)
  const [test, setTest] = useState('')
  const { register, watch, handleSubmit, trigger, getValues, setValue, setError: fieldError, formState: { errors } } = useForm<Fields>({ defaultValues: defaults(existing), resolver: zodResolver(connectionFields) })
  const type = watch('type')
  const mongo = type === 'MONGODB'
  const stringMode = watch('mode') === 'string'

  function detectType(value: string) {
    if (existing) return
    const text = value.trim().toLowerCase()
    if (text.startsWith('mongodb')) setValue('type', 'MONGODB')
    else if (text.startsWith('mysql') || text.startsWith('jdbc:mysql')) setValue('type', 'MYSQL')
  }

  function validateCredentials(fields: Fields) {
    if (fields.mode === 'string') {
      if (!fields.connectionString && existing?.uriConfigured) return true
      if (connectionStringPattern.test(fields.connectionString)) return true
      fieldError('connectionString', { message: 'Paste a connection string that starts with mysql:// or mongodb://.' })
      return false
    }
    let valid = true
    if (!fields.host) { fieldError('host', { message: 'Enter the database host.' }); valid = false }
    if (!fields.database) { fieldError('database', { message: 'Enter the database name.' }); valid = false }
    return valid
  }

  async function submit(fields: Fields, action: 'save' | 'test') {
    setError(null)
    setTest('')
    if (!validateCredentials(fields)) {
      setStep(1)
      return
    }
    setBusy(action)
    try {
      const body = request(fields)
      if (action === 'test') {
        const response = await api<ConnectionTest>('/connections/test', json('POST', { ...body, id: existing?.id }))
        if (!response.ok) throw new Error(response.message || 'Unable to connect to the database.')
        setTest(response.message || 'Connection succeeded.')
      } else {
        const path = existing ? '/connections/' + existing.id : '/connections'
        await api<Connection>(path, json(existing ? 'PUT' : 'POST', body))
        await cache.invalidateQueries({ queryKey: ['connections'] })
        if (existing) await cache.invalidateQueries({ queryKey: ['schema', existing.id] })
        onClose()
      }
    } catch (exception) {
      setError(exception)
    } finally {
      setBusy(null)
    }
  }

  return <section className="form-card" aria-labelledby="connection-form-title">
    <div className="card-heading">
      <div><h2 id="connection-form-title">{existing ? 'Edit connection' : 'New connection'}</h2><p>{step === 1 ? 'Database and credentials' : 'Access policies and limits'}</p></div>
      <Button variant="ghost" size="icon" aria-label="Close connection form" disabled={!!busy} onClick={onClose}><X size={19} /></Button>
    </div>
    <form onSubmit={handleSubmit((fields) => submit(fields, 'save'))}>
      {step === 1 ? <div className="form-grid">
        <label>Connection name<input {...register('name')} placeholder="Sales database" />{errors.name && <small className="field-error">{errors.name.message}</small>}</label>
        <label>Connection method<select {...register('mode', { onChange: (event) => setValue('tlsMode', event.target.value === 'string' ? '' : 'REQUIRED') })}>
          <option value="string">Connection string</option><option value="host">Individual fields</option>
        </select></label>
        <label>Database type<select {...register('type', { onChange: () => { setValue('port', ''); setValue('tlsMode', stringMode ? '' : 'REQUIRED') } })} disabled={!!existing}>
          <option value="MYSQL">MySQL</option><option value="MONGODB">MongoDB</option>
        </select></label>
        {stringMode ? <>
          <label className="span-two">Connection string <small>Detects MySQL or MongoDB. Leave the password out and enter it below.</small>
            <input {...register('connectionString', { onChange: (event) => detectType(event.target.value) })} autoComplete="off" spellCheck={false}
              placeholder={existing?.uriConfigured ? 'Leave blank to keep the current connection string' : examples[type]} />
            {errors.connectionString && <small className="field-error">{errors.connectionString.message}</small>}</label>
          <label>Password<input type="password" {...register('password')} autoComplete="new-password" placeholder={existing ? 'Leave blank to keep the current password' : undefined} /></label>
          <label>Database name <small>If not in the string</small><input {...register('database')} placeholder="sales" />{errors.database && <small className="field-error">{errors.database.message}</small>}</label>
          <label>TLS mode<select {...register('tlsMode')}><option value="">From connection string</option>{tlsModes[type].map((mode) => <option key={mode}>{mode}</option>)}</select></label>
        </> : <>
          <label>Database name<input {...register('database')} placeholder="analytics" />{errors.database && <small className="field-error">{errors.database.message}</small>}</label>
          <label>Host<input {...register('host')} placeholder="db.example.internal" />{errors.host && <small className="field-error">{errors.host.message}</small>}</label>
          <label>Port<input {...register('port')} inputMode="numeric" placeholder={mongo ? '27017' : '3306'} />{errors.port && <small className="field-error">{errors.port.message}</small>}</label>
          <label>Read-only username<input {...register('username')} autoComplete="off" /></label>
          <label>Password<input type="password" {...register('password')} autoComplete="new-password" placeholder={existing ? 'Leave blank to retain the current password' : undefined} /></label>
          <label>TLS mode<select {...register('tlsMode')}>{tlsModes[type].map((mode) => <option key={mode}>{mode}</option>)}</select></label>
          {mongo && <><label>Authentication database<input {...register('authDatabase')} placeholder="admin" /></label><label>Replica set<input {...register('replicaSet')} /></label></>}
        </>}
      </div> : <div className="form-grid">
        <label className="span-two">Allowed tables or collections <small>Separate names with commas. Leave empty to use everything the database account can access.</small><input {...register('allowedEntities')} placeholder="orders, products" /></label>
        <label className="span-two">Excluded fields <small>Separate entity-qualified fields with commas.</small><input {...register('excludedFields')} placeholder="customers.email, customers.phone" /></label>
        <label>Connect timeout (seconds)<input inputMode="numeric" {...register('connectTimeoutSeconds')} />{errors.connectTimeoutSeconds && <small className="field-error">{errors.connectTimeoutSeconds.message}</small>}</label>
        <label>Query timeout (seconds)<input inputMode="numeric" {...register('queryTimeoutSeconds')} />{errors.queryTimeoutSeconds && <small className="field-error">{errors.queryTimeoutSeconds.message}</small>}</label>
        <label>Maximum pool size<input inputMode="numeric" {...register('maxPoolSize')} />{errors.maxPoolSize && <small className="field-error">{errors.maxPoolSize.message}</small>}</label>
        <label className="checkbox-field"><input type="checkbox" {...register('enabled')} /> Enabled</label>
      </div>}
      {error != null && <Failure error={error} />}
      {test && <p className="success-message" role="status">{test}</p>}
      <div className="form-actions">
        <Button variant="outline" disabled={!!busy} onClick={() => void handleSubmit((fields) => submit(fields, 'test'))()}><FlaskConical size={16} />{busy === 'test' ? 'Testing…' : 'Test settings'}</Button>
        {step === 1 ? <Button disabled={!!busy} onClick={async () => {
          if (await trigger(['name', 'database', 'port']) && validateCredentials(getValues())) setStep(2)
        }}>Access policies</Button> : <>
          <Button variant="ghost" disabled={!!busy} onClick={() => setStep(1)}>Back</Button>
          <Button type="submit" disabled={!!busy}>{busy === 'save' ? 'Saving…' : 'Save connection'}</Button>
        </>}
      </div>
    </form>
  </section>
}

function ConnectionCard({ connection, manage, edit }: { connection: Connection; manage: boolean; edit: () => void }) {
  const cache = useQueryClient()
  const setConnectionId = useWorkspace((state) => state.setConnectionId)
  const [deleting, setDeleting] = useState(false)
  const check = useMutation({
    mutationFn: () => api<ConnectionTest>('/connections/' + connection.id + '/test', json('POST')),
  })
  const remove = useMutation({
    mutationFn: () => api<void>('/connections/' + connection.id, json('DELETE')),
    onSuccess: () => { void cache.invalidateQueries({ queryKey: ['connections'] }) },
  })
  const connected = check.data?.ok ?? connection.status === 'CONNECTED'
  return <article className="connection-card">
    <div className="card-heading">
      <span className={'feature-icon ' + (connection.type === 'MYSQL' ? 'mysql-icon' : '')}>
        {connection.type === 'MYSQL' ? <Database size={21} /> : <Leaf size={21} />}
      </span>
      <span className={'connection-state' + (connected && connection.enabled ? ' connection-enabled' : '')}>{!connection.enabled ? 'Disabled' : connected ? 'Connected' : check.data ? 'Unavailable' : 'Unverified'}</span>
    </div>
    <h2>{connection.name}</h2>
    <p className="muted">{connection.type === 'MYSQL' ? 'MySQL' : 'MongoDB'} · {connection.database}</p>
    <dl className="connection-meta">
      <div><dt>Host</dt><dd>{connection.host || 'Connection URI'}</dd></div>
      <div><dt>Accessible entities</dt><dd>{connection.lastSchemaRefresh ? connection.entityCount : connection.allowedEntities?.length || 'All permitted'}</dd></div>
      <div><dt>Last schema refresh</dt><dd>{formatDate(connection.lastSchemaRefresh)}</dd></div>
    </dl>
    <div className="card-actions">
      {connection.enabled && <Button asChild variant="outline" size="sm"><Link to="/" onClick={() => setConnectionId(connection.id)}>Open analytics</Link></Button>}
      {manage && <>
        <Button variant="ghost" size="icon" aria-label={'Test ' + connection.name} title="Test connection" disabled={check.isPending} onClick={() => check.mutate()}><FlaskConical size={17} /></Button>
        <Button variant="ghost" size="icon" aria-label={'Edit ' + connection.name} title="Edit connection" onClick={edit}><Edit2 size={16} /></Button>
        <Button variant="ghost" size="icon" aria-label={'Delete ' + connection.name} title="Delete connection" onClick={() => setDeleting(!deleting)}><Trash2 size={16} /></Button>
      </>}
    </div>
    {deleting && <div className="inline-confirm"><span>Delete this connection?</span><Button size="sm" variant="danger" onClick={() => remove.mutate()} disabled={remove.isPending}>Delete</Button><Button size="sm" variant="ghost" onClick={() => setDeleting(false)}>Cancel</Button></div>}
    {check.isPending && <Loading label="Checking connection…" />}
    {check.isError && <Failure error={check.error} />}
    {check.isSuccess && (!check.data.ok ? <Failure error={check.data.message ?? 'Unable to connect.'} /> : <p className="success-message" role="status">{check.data.message ?? 'Connection succeeded.'}</p>)}
    {remove.isError && <Failure error={remove.error} />}
  </article>
}

export default function ConnectionsPage() {
  const connections = useConnections()
  const manage = useWorkspace((state) => isWorkspaceAdmin(state.session?.user))
  const [form, setForm] = useState<Connection | 'new' | null>(null)
  const create = manage && <Button onClick={() => setForm('new')}><Plus size={17} /> Add connection</Button>

  return <main className="page-content">
    <PageHeading title="Connections" description="Manage the MySQL and MongoDB databases available for analysis." action={create} />
    {form && <ConnectionForm key={form === 'new' ? 'new' : form.id} existing={form === 'new' ? undefined : form} onClose={() => setForm(null)} />}
    {connections.isPending && <Loading label="Loading connections…" />}
    {connections.isError && <Failure error={connections.error} />}
    {connections.data?.length === 0 && !form && <EmptyState icon={Database} title="No database connections" description={manage ? 'Add a connection using an account with read-only privileges.' : 'Ask your workspace administrator to add a database connection.'} action={create} />}
    {!!connections.data?.length && <div className="card-grid">{connections.data.map((connection) => <ConnectionCard key={connection.id} connection={connection} manage={manage} edit={() => setForm(connection)} />)}</div>}
  </main>
}
