import { AlertCircle, AudioLines, LoaderCircle, type LucideIcon } from 'lucide-react'
import type { ReactNode } from 'react'

export function Brand({ iconOnly = false }: { iconOnly?: boolean }) {
  return <span className="brand"><span className="brand-icon"><AudioLines aria-hidden size={21} strokeWidth={2.3} /></span>{!iconOnly && <span>DataTalk <strong>AI</strong></span>}</span>
}

export function PageHeading({ title, description, action }: { title: string; description?: string; action?: ReactNode }) {
  return <section className="page-heading"><div><h1>{title}</h1>{description && <p>{description}</p>}</div>{action}</section>
}

export function EmptyState({ icon: Icon, title, description, action }: { icon: LucideIcon; title: string; description?: string; action?: ReactNode }) {
  return <div className="empty-state"><span className="feature-icon"><Icon size={23} aria-hidden /></span><h2>{title}</h2>{description && <p>{description}</p>}{action}</div>
}

export function Loading({ label = 'Loading…' }: { label?: string }) {
  return <div className="loading" role="status"><LoaderCircle size={18} className="animate-spin" aria-hidden />{label}</div>
}

export function Failure({ error }: { error: unknown }) {
  return <div className="failure" role="alert"><AlertCircle size={17} aria-hidden />{error instanceof Error ? error.message : String(error)}</div>
}

export function formatDate(value?: string) {
  return value ? new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(value)) : '—'
}
