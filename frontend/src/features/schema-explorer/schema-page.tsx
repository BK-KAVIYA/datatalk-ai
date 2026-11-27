import { useMutation, useQueryClient } from '@tanstack/react-query'
import { ArrowRightLeft, ChevronRight, Database, ListTree, RefreshCw, Search, ShieldCheck } from 'lucide-react'
import { useState } from 'react'
import { Link } from 'react-router-dom'
import { EmptyState, Failure, Loading, PageHeading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { useConnections, useSchema } from '@/hooks/data'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import type { Schema } from '@/types/api'
import { ApprovedRelationships } from './approved-relationships'
import { isWorkspaceAdmin } from '@/types/api'

const percentage = new Intl.NumberFormat(undefined, { style: 'percent', maximumFractionDigits: 1 })

export default function SchemaPage() {
  const connectionId = useWorkspace((state) => state.connectionId)
  const admin = useWorkspace((state) => isWorkspaceAdmin(state.session?.user))
  const connections = useConnections()
  const schema = useSchema(connectionId || undefined)
  const cache = useQueryClient()
  const [search, setSearch] = useState('')
  const [activeEntity, setActiveEntity] = useState('')
  const refresh = useMutation({
    mutationFn: () => api<Schema>('/connections/' + connectionId + '/refresh-schema', json('POST')),
    onSuccess: () => {
      void cache.invalidateQueries({ queryKey: ['schema', connectionId] })
      void cache.invalidateQueries({ queryKey: ['connections'] })
    },
  })
  const match = search.trim().toLowerCase()
  const available = schema.data?.entities ?? []
  const entities = available.filter((entity) => entity.name.toLowerCase().includes(match) || entity.fields.some((field) => field.name.toLowerCase().includes(match)))
  const selected = entities.find((entity) => entity.name === activeEntity) ?? entities[0]
  const selectedFields = selected?.fields.filter((field) => selected.name.toLowerCase().includes(match) || field.name.toLowerCase().includes(match)) ?? []
  const metadata = selected?.metadata
  const mongo = connections.data?.find(({ id }) => id === connectionId)?.type === 'MONGODB'

  return <main className="page-content">
    <PageHeading title="Schema explorer" description="Browse the tables, collections, and fields available for analysis."
      action={admin && connectionId && <Button variant="outline" disabled={refresh.isPending} onClick={() => refresh.mutate()}><RefreshCw size={16} className={refresh.isPending ? 'animate-spin' : ''} /> Refresh schema</Button>} />
    {refresh.isError && <Failure error={refresh.error} />}
    {!connectionId ? <EmptyState icon={Database} title="Select a database" description="Add a database connection to explore its schema."
      action={<Button asChild variant="outline"><Link to="/connections">View connections</Link></Button>} /> : <>
      {schema.isPending && <Loading label="Discovering database schema…" />}
      {schema.isError && <Failure error={schema.error} />}
      {schema.isSuccess && <div className="schema-browser">
        <aside className="schema-tree" aria-label="Tables and collections">
          <label className="search-field"><Search size={17} aria-hidden /><input value={search} onChange={(event) => setSearch(event.target.value)} placeholder="Search schema…" aria-label="Search tables and fields" /></label>
          {entities.map((entity) => <button className={'tree-entry' + (selected === entity ? ' tree-selected' : '')} key={entity.name} onClick={() => setActiveEntity(entity.name)} aria-pressed={selected === entity}>
            <ChevronRight size={13} aria-hidden /><ListTree size={16} aria-hidden /><span>{entity.name}</span><small>{entity.entityType.toLowerCase()}</small>
          </button>)}
          {!entities.length && <p className="muted">{search ? 'No entities match your search.' : 'No accessible entities.'}</p>}
        </aside>
        {selected ? <section className="schema-detail">
          <div className="card-heading"><div><h2>{selected.name}</h2><p>{selectedFields.length} fields</p></div><span className="small-tag">{selected.entityType}</span></div>
          <div className="table-scroll"><table>
            <thead><tr><th scope="col">Field</th><th scope="col">Type</th><th scope="col">Nullable</th>
              {metadata?.fieldDescriptions && <th scope="col">Description</th>}
              {metadata?.fieldOccurrences && <th scope="col">Sample presence</th>}
            </tr></thead>
            <tbody>{selectedFields.map((field) => {
              const presence = metadata?.fieldOccurrences?.[field.name]
              return <tr key={field.name}>
                <th scope="row"><code>{field.name}</code>
                  {metadata?.primaryKey?.includes(field.name) && <span className="small-tag">Primary key</span>}
                  {field.sensitive && <span className="small-tag"><ShieldCheck size={14} /> Sensitive</span>}
                </th>
                <td><code>{field.dataType}</code></td><td>{field.nullable ? 'Yes' : 'No'}</td>
                {metadata?.fieldDescriptions && <td className="field-description">{metadata.fieldDescriptions[field.name] ?? '—'}</td>}
                {metadata?.fieldOccurrences && <td>{typeof presence === 'number' ? percentage.format(presence) : '—'}</td>}
              </tr>
            })}</tbody>
          </table></div>
          {!!metadata?.indexes?.length && <div className="relationship-list">
            <h3>Indexes</h3>
            <ul>{metadata.indexes.map((index) => <li key={index.name}>
              <code>{index.name}</code><span>({index.fields.join(', ')})</span>{index.unique && <span className="small-tag">Unique</span>}
            </li>)}</ul>
          </div>}
          {!!selected.relationships?.length && <div className="relationship-list"><h3>Relationships</h3><ul>{selected.relationships.map(({ field, targetEntity, targetField }, index) =>
            <li key={field + '-' + index}><code>{field}</code><ArrowRightLeft size={14} aria-hidden /><code>{targetEntity}.{targetField}</code></li>)}</ul></div>}
        </section> : <div className="schema-detail"><EmptyState icon={ListTree} title="No schema results" /></div>}
      </div>}
      {admin && mongo && schema.data && <ApprovedRelationships key={connectionId} connectionId={connectionId} entities={available} />}
    </>}
  </main>
}
