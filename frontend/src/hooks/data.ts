import { useQuery } from '@tanstack/react-query'
import { api } from '@/services/api'
import type { Connection, Conversation, Model, Schema } from '@/types/api'

export function useConnections() {
  return useQuery({ queryKey: ['connections'], queryFn: ({ signal }) => api<Connection[]>('/connections', { signal }) })
}

export function useConversations() {
  return useQuery({ queryKey: ['conversations'], queryFn: ({ signal }) => api<Conversation[]>('/conversations', { signal }) })
}

export function useConversation(id?: string) {
  return useQuery({ queryKey: ['conversation', id], enabled: Boolean(id), queryFn: ({ signal }) => api<Conversation>('/conversations/' + id, { signal }) })
}

export function useModels() {
  return useQuery({ queryKey: ['models'], queryFn: ({ signal }) => api<Model[]>('/models', { signal }) })
}

export function useSchema(id?: string) {
  return useQuery({ queryKey: ['schema', id], enabled: Boolean(id), queryFn: ({ signal }) => api<Schema>('/connections/' + id + '/schema', { signal }) })
}
