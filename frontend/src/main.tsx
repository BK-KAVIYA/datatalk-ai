import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { BrowserRouter } from 'react-router-dom'
import { App } from '@/app/app'
import { useWorkspace } from '@/stores/workspace'
import '@/app/styles.css'

const cache = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: 30_000, refetchOnWindowFocus: false } } })
useWorkspace.subscribe((state, previous) => {
  if (previous.session && state.session?.user.id !== previous.session.user.id) cache.clear()
})

const root = document.getElementById('root')
if (!root) throw new Error('The workspace container is missing.')
createRoot(root).render(<StrictMode><QueryClientProvider client={cache}><BrowserRouter><App /></BrowserRouter></QueryClientProvider></StrictMode>)
