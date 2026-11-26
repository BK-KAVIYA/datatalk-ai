import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Plus } from 'lucide-react'
import { useState } from 'react'
import { Failure, Loading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { api, json } from '@/services/api'
import type { Entity } from '@/types/api'

interface Relationship {
  id: string
  entity: string
  field: string
  targetEntity: string
  targetField: string
}

function QualifiedField({ legend, entityName, fieldName, entities }: {
  legend: string; entityName: string; fieldName: string; entities: Entity[]
}) {
  const [entity, setEntity] = useState('')
  const fields = entities.find((item) => item.name === entity)?.fields ?? []
  return <fieldset className="relationship-fields">
    <legend>{legend}</legend>
    <label>Collection<select name={entityName} required value={entity} onChange={(event) => setEntity(event.target.value)}>
      <option value="">Choose a collection</option>
      {entities.map(({ name }) => <option key={name}>{name}</option>)}
    </select></label>
    <label>Field<select key={entity} name={fieldName} required defaultValue="" disabled={!entity}>
      <option value="">Choose a field</option>
      {fields.map(({ name }) => <option key={name}>{name}</option>)}
    </select></label>
  </fieldset>
}

export function ApprovedRelationships({ connectionId, entities }: { connectionId: string; entities: Entity[] }) {
  const cache = useQueryClient()
  const path = '/connections/' + encodeURIComponent(connectionId) + '/relationships'
  const queryKey = ['relationships', connectionId]
  const [adding, setAdding] = useState(false)
  const [deleting, setDeleting] = useState('')
  const relationships = useQuery({ queryKey, queryFn: ({ signal }) => api<Relationship[]>(path, { signal }) })
  function refresh() {
    void cache.invalidateQueries({ queryKey })
    void cache.invalidateQueries({ queryKey: ['schema', connectionId] })
  }
  const create = useMutation({
    mutationFn: (input: Record<string, FormDataEntryValue>) => api<Relationship>(path, json('POST', input)),
    onSuccess: () => { setAdding(false); refresh() },
  })
  const remove = useMutation({
    mutationFn: (id: string) => api<void>(path + '/' + encodeURIComponent(id), json('DELETE')),
    onSuccess: () => { setDeleting(''); refresh() },
  })

  return <section className="form-card" aria-labelledby="approved-relationships-heading">
    <div className="card-heading">
      <h2 id="approved-relationships-heading">Approved MongoDB relationships</h2>
      {!adding && <Button size="sm" variant="outline" disabled={!entities.length} onClick={() => { create.reset(); setAdding(true) }}><Plus size={16} />Add relationship</Button>}
    </div>
    {adding && <form onSubmit={(event) => {
      event.preventDefault()
      create.mutate(Object.fromEntries(new FormData(event.currentTarget)))
    }}>
      <div className="form-grid">
        <QualifiedField legend="Source" entityName="entity" fieldName="field" entities={entities} />
        <QualifiedField legend="Target" entityName="targetEntity" fieldName="targetField" entities={entities} />
      </div>
      {create.isError && <Failure error={create.error} />}
      <div className="form-actions">
        <Button variant="ghost" disabled={create.isPending} onClick={() => setAdding(false)}>Cancel</Button>
        <Button type="submit" disabled={create.isPending}>{create.isPending ? 'Saving…' : 'Save relationship'}</Button>
      </div>
    </form>}
    {relationships.isPending && <Loading label="Loading approved relationships…" />}
    {relationships.isError && <Failure error={relationships.error} />}
    {remove.isError && <Failure error={remove.error} />}
    {relationships.data?.length === 0 && !adding && <p className="muted">No approved relationships.</p>}
    {!!relationships.data?.length && <div className="table-scroll"><table>
      <thead><tr><th scope="col">Source</th><th scope="col">Target</th><th scope="col">Actions</th></tr></thead>
      <tbody>{relationships.data.map(({ id, entity, field, targetEntity, targetField }) => <tr key={id}>
        <td><code>{entity}.{field}</code></td><td><code>{targetEntity}.{targetField}</code></td>
        <td>{deleting === id ? <div className="row-actions">
          <Button size="sm" variant="danger" disabled={remove.isPending} onClick={() => remove.mutate(id)}>Confirm removal</Button>
          <Button size="sm" variant="ghost" disabled={remove.isPending} onClick={() => setDeleting('')}>Cancel</Button>
        </div> : <Button size="sm" variant="ghost" disabled={remove.isPending} onClick={() => { remove.reset(); setDeleting(id) }}>Remove</Button>}</td>
      </tr>)}</tbody>
    </table></div>}
  </section>
}
