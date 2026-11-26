import { Check, Copy } from 'lucide-react'
import { useMemo, useState } from 'react'
import { Button } from '@/components/ui/button'

type DiagramField = { name: string; type: string; pk?: boolean; fk?: boolean }
type DiagramEntity = { name: string; type?: string; fields: DiagramField[]; more?: number }
type DiagramRelationship = { from: string; field: string; to: string; toField: string }
type Diagram = { entities: DiagramEntity[]; relationships: DiagramRelationship[] }

const WIDTH = 236
const HEADER = 34
const ROW = 22
const PADDING = 10
const COLUMN_GAP = 96
const ROW_GAP = 28

function parse(source: string): Diagram | null {
  try {
    const value = JSON.parse(source) as Diagram
    if (!Array.isArray(value?.entities) || !Array.isArray(value?.relationships)) return null
    const names = new Set(value.entities.map((entity) => entity.name))
    return {
      entities: value.entities.filter((entity) => typeof entity.name === 'string' && Array.isArray(entity.fields)),
      relationships: value.relationships.filter((link) => names.has(link.from) && names.has(link.to)),
    }
  } catch {
    return null
  }
}

function height(entity: DiagramEntity) {
  return HEADER + (entity.fields.length + (entity.more ? 1 : 0)) * ROW + PADDING
}

/** Referenced entities go in the left columns and the entities that point at them to the right. */
function layout(diagram: Diagram) {
  const outgoing = new Map(diagram.entities.map((entity) => [entity.name,
    diagram.relationships.filter((link) => link.from === entity.name && link.to !== entity.name).map((link) => link.to)]))
  const levels = new Map<string, number>()
  const visiting = new Set<string>()
  const level = (name: string): number => {
    if (levels.has(name)) return levels.get(name)!
    if (visiting.has(name)) return 0
    visiting.add(name)
    const targets = outgoing.get(name) ?? []
    const value = targets.length ? 1 + Math.max(...targets.map(level)) : 0
    visiting.delete(name)
    levels.set(name, value)
    return value
  }
  diagram.entities.forEach((entity) => level(entity.name))
  const columns: DiagramEntity[][] = []
  diagram.entities.forEach((entity) => { (columns[levels.get(entity.name)!] ??= []).push(entity) })
  const positions = new Map<string, { x: number; y: number; h: number }>()
  columns.forEach((column, index) => {
    // Keep each entity near the entities it references, which already have positions.
    const anchor = (entity: DiagramEntity) => {
      const ys = (outgoing.get(entity.name) ?? []).map((name) => positions.get(name)?.y).filter((y): y is number => y !== undefined)
      return ys.length ? ys.reduce((sum, y) => sum + y, 0) / ys.length : Number.MAX_SAFE_INTEGER
    }
    let y = 0
    ;[...column].sort((a, b) => anchor(a) - anchor(b) || a.name.localeCompare(b.name)).forEach((entity) => {
      positions.set(entity.name, { x: index * (WIDTH + COLUMN_GAP), y, h: height(entity) })
      y += height(entity) + ROW_GAP
    })
  })
  const width = Math.max(columns.length, 1) * (WIDTH + COLUMN_GAP) - COLUMN_GAP
  const total = Math.max(0, ...[...positions.values()].map((position) => position.y + position.h))
  return { positions, width, height: total }
}

function rowY(entity: DiagramEntity | undefined, field: string, top: number) {
  const index = entity ? entity.fields.findIndex((item) => item.name === field) : -1
  return top + HEADER + (index < 0 ? 0 : index) * ROW + ROW / 2
}

function mermaid(diagram: Diagram) {
  const safe = (value: string) => value.replace(/[^A-Za-z0-9_]/g, '_')
  const lines = ['erDiagram']
  diagram.entities.forEach((entity) => {
    lines.push(`  ${safe(entity.name)} {`)
    entity.fields.forEach((field) => {
      const keys = [field.pk && 'PK', field.fk && 'FK'].filter(Boolean).join(',')
      lines.push(`    ${safe(field.type || 'unknown')} ${safe(field.name)}${keys ? ' ' + keys : ''}`)
    })
    lines.push('  }')
  })
  diagram.relationships.forEach((link) => lines.push(`  ${safe(link.to)} ||--o{ ${safe(link.from)} : "${safe(link.field)}"`))
  return lines.join('\n')
}

export function ErDiagram({ source }: { source: string }) {
  const diagram = useMemo(() => parse(source), [source])
  const [focus, setFocus] = useState<string | null>(null)
  const [copied, setCopied] = useState(false)
  const placed = useMemo(() => diagram && layout(diagram), [diagram])
  if (!diagram || !placed) return <p className="field-error">The diagram could not be displayed.</p>
  const byName = new Map(diagram.entities.map((entity) => [entity.name, entity]))
  const margin = 16
  const loop = 40

  const edges = diagram.relationships.map((link, index) => {
    const from = placed.positions.get(link.from)!
    const to = placed.positions.get(link.to)!
    const y1 = rowY(byName.get(link.from), link.field, from.y)
    const y2 = rowY(byName.get(link.to), link.toField, to.y)
    let path: string
    if (link.from === link.to || Math.abs(from.x - to.x) < WIDTH) {
      const x = Math.max(from.x, to.x) + WIDTH
      path = `M ${x} ${y1} C ${x + loop} ${y1}, ${x + loop} ${y2}, ${x} ${y2}`
    } else if (to.x < from.x) {
      const x1 = from.x
      const x2 = to.x + WIDTH
      const bend = (x1 - x2) / 2
      path = `M ${x1} ${y1} C ${x1 - bend} ${y1}, ${x2 + bend} ${y2}, ${x2} ${y2}`
    } else {
      const x1 = from.x + WIDTH
      const x2 = to.x
      const bend = (x2 - x1) / 2
      path = `M ${x1} ${y1} C ${x1 + bend} ${y1}, ${x2 - bend} ${y2}, ${x2} ${y2}`
    }
    const active = !focus || focus === link.from || focus === link.to
    return <path key={index} d={path} fill="none" stroke="var(--accent)" strokeWidth={active && focus ? 2.2 : 1.5}
      opacity={active ? 0.95 : 0.15} markerEnd="url(#erd-arrow)" markerStart="url(#erd-many)">
      <title>{`${link.from}.${link.field} → ${link.to}.${link.toField}`}</title>
    </path>
  })

  async function copy() {
    try {
      await navigator.clipboard.writeText(mermaid(diagram!))
      setCopied(true)
      setTimeout(() => setCopied(false), 1800)
    } catch {
      setCopied(false)
    }
  }

  return <figure className="er-diagram">
    <div className="er-diagram-actions">
      <Button variant="outline" size="sm" onClick={() => void copy()}>{copied ? <Check size={15} /> : <Copy size={15} />}{copied ? 'Copied' : 'Copy as Mermaid'}</Button>
    </div>
    <div className="er-diagram-canvas">
      <svg width={placed.width + margin * 2 + loop} height={placed.height + margin * 2} role="img"
        aria-label={`Entity relationship diagram with ${diagram.entities.length} entities and ${diagram.relationships.length} relationships`}>
        <defs>
          <marker id="erd-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
            <path d="M 0 0 L 10 5 L 0 10 z" fill="var(--accent)" />
          </marker>
          <marker id="erd-many" viewBox="0 0 10 10" refX="5" refY="5" markerWidth="6" markerHeight="6">
            <circle cx="5" cy="5" r="3.5" fill="var(--surface)" stroke="var(--accent)" strokeWidth="1.6" />
          </marker>
        </defs>
        <g transform={`translate(${margin} ${margin})`}>
          {edges}
          {diagram.entities.map((entity) => {
            const position = placed.positions.get(entity.name)!
            const dimmed = focus && focus !== entity.name && !diagram.relationships.some((link) =>
              (link.from === focus && link.to === entity.name) || (link.to === focus && link.from === entity.name))
            return <g key={entity.name} transform={`translate(${position.x} ${position.y})`} opacity={dimmed ? 0.4 : 1}
              onMouseEnter={() => setFocus(entity.name)} onMouseLeave={() => setFocus(null)}>
              <rect width={WIDTH} height={position.h} rx="9" fill="var(--surface)" stroke={focus === entity.name ? 'var(--accent)' : 'var(--line)'} strokeWidth="1.4" />
              <path d={`M 0 9 a 9 9 0 0 1 9 -9 h ${WIDTH - 18} a 9 9 0 0 1 9 9 v ${HEADER - 9} h ${-WIDTH} z`} fill="var(--accent-layer)" />
              <text x="12" y={HEADER / 2 + 5} fontSize="13.5" fontWeight="700" fill="var(--accent-text)">{entity.name}</text>
              {entity.type && entity.type !== 'TABLE' && <text x={WIDTH - 12} y={HEADER / 2 + 4} fontSize="10.5" textAnchor="end" fill="var(--muted)">{entity.type.toLowerCase()}</text>}
              {entity.fields.map((field, index) => {
                const y = HEADER + index * ROW + ROW / 2 + 4
                return <g key={field.name}>
                  {field.pk && <text x="12" y={y} fontSize="9.5" fontWeight="700" fill="var(--accent-text)">PK</text>}
                  {field.fk && <text x={field.pk ? 30 : 12} y={y} fontSize="9.5" fontWeight="700" fill="var(--success)">FK</text>}
                  <text x={field.pk && field.fk ? 50 : field.pk || field.fk ? 32 : 12} y={y} fontSize="12.5"
                    fontWeight={field.pk ? 650 : 400} fill="var(--text)">{field.name}</text>
                  <text x={WIDTH - 12} y={y} fontSize="11" textAnchor="end" fill="var(--muted)">{field.type.toLowerCase()}</text>
                </g>
              })}
              {!!entity.more && <text x="12" y={HEADER + entity.fields.length * ROW + ROW / 2 + 4} fontSize="11.5"
                fill="var(--muted)">{`…and ${entity.more} more fields`}</text>}
            </g>
          })}
        </g>
      </svg>
    </div>
    <figcaption>Hover a table to highlight its relationships. ○ marks the referencing side, ▶ the referenced key.</figcaption>
  </figure>
}
