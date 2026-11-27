import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useNavigate } from 'react-router-dom'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'

/**
 * Ends the session on the server, then always clears it in this tab, so the person is never stuck signed in
 * because the server could not be reached. In that case the server session simply expires on its own.
 */
export function useSignOut() {
  const setSession = useWorkspace((state) => state.setSession)
  const cache = useQueryClient()
  const navigate = useNavigate()
  return useMutation({
    mutationFn: async () => {
      await api<void>('/auth/logout', json('POST'), false).catch(() => undefined)
    },
    onSettled: async () => {
      await cache.cancelQueries()
      cache.clear()
      setSession(null)
      navigate('/login', { replace: true })
    },
  })
}
