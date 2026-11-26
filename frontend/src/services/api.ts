import { useWorkspace } from '@/stores/workspace'
import type { Session } from '@/types/api'

const prefix = '/api/v1'

export class ApiError extends Error {
  constructor(message: string, readonly status: number, readonly code?: string) {
    super(message)
  }
}

export async function responseError(response: Response) {
  const body = await response.json().catch(() => null)
  return new ApiError(body?.message || 'Request failed. Please try again.', response.status, body?.code)
}

let refreshInFlight: Promise<Session | null> | undefined

export function refreshSession() {
  if (refreshInFlight) return refreshInFlight
  const originalSession = useWorkspace.getState().session
  refreshInFlight = fetch(prefix + '/auth/refresh', { method: 'POST', credentials: 'same-origin' })
    .then(async (response) => response.ok ? await response.json() as Session : null)
    .then((session) => {
      if (useWorkspace.getState().session !== originalSession) return useWorkspace.getState().session
      useWorkspace.getState().setSession(session)
      return session
    })
    .finally(() => { refreshInFlight = undefined })
  return refreshInFlight
}

export async function apiResponse(path: string, init: RequestInit = {}, authenticate = true) {
  const headers = new Headers(init.headers)
  if (init.body && !headers.has('Content-Type')) headers.set('Content-Type', 'application/json')

  const request = (token?: string) => {
    if (token) headers.set('Authorization', 'Bearer ' + token)
    return fetch(prefix + path, { ...init, headers, credentials: 'same-origin' })
  }

  const session = useWorkspace.getState().session
  let response = await request(authenticate ? session?.accessToken : undefined)
  if (authenticate && session && response.status === 401 && !init.signal?.aborted) {
    const current = useWorkspace.getState().session
    if (current?.user.id === session.user.id) {
      const refreshed = current === session ? await refreshSession() : current
      if (refreshed?.user.id === session.user.id) response = await request(refreshed.accessToken)
    }
  }
  if (!response.ok) throw await responseError(response)
  return response
}

export async function api<T>(path: string, init?: RequestInit, authenticate?: boolean): Promise<T> {
  const response = await apiResponse(path, init, authenticate)
  if (response.status === 204 || response.headers.get('Content-Length') === '0') return undefined as T
  const body = await response.text()
  return (body ? JSON.parse(body) : undefined) as T
}

export function json(method: string, body?: unknown): RequestInit {
  return { method, ...(body === undefined ? {} : { body: JSON.stringify(body) }) }
}

export async function download(path: string, filename: string) {
  const response = await apiResponse(path)
  const url = URL.createObjectURL(await response.blob())
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
