import { create } from 'zustand'
import type { Session } from '@/types/api'

interface WorkspaceState {
  session: Session | null
  setSession: (session: Session | null) => void
  connectionId: string
  setConnectionId: (id: string) => void
  model: string
  setModel: (model: string) => void
  theme: 'light' | 'dark'
  toggleTheme: () => void
}

const theme = localStorage.getItem('datatalk-theme') === 'dark' ? 'dark' : 'light'
document.documentElement.dataset.theme = theme

export const useWorkspace = create<WorkspaceState>((set) => ({
  session: null,
  setSession: (session) => set({ session, ...(session === null ? { connectionId: '', model: '' } : {}) }),
  connectionId: '',
  setConnectionId: (connectionId) => set({ connectionId }),
  model: '',
  setModel: (model) => set({ model }),
  theme,
  toggleTheme: () => set(({ theme }) => {
    const next = theme === 'light' ? 'dark' : 'light'
    document.documentElement.dataset.theme = next
    localStorage.setItem('datatalk-theme', next)
    return { theme: next }
  }),
}))
