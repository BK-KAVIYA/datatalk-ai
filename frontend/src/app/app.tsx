import { Suspense, lazy, useEffect, useState } from 'react'
import { Navigate, Route, Routes } from 'react-router-dom'
import { Loading } from '@/components/common'
import AuthPage from '@/features/auth/auth-page'
import WelcomePage from '@/features/onboarding/welcome-page'
import ChatPage from '@/features/chat/chat-page'
import { refreshSession } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import { isPlatformAdmin, isWorkspaceAdmin } from '@/types/api'
import Layout from './layout'

const ConnectionsPage = lazy(() => import('@/features/connections/connections-page'))
const DashboardsPage = lazy(() => import('@/features/dashboards/dashboards-page'))
const ModelsPage = lazy(() => import('@/features/model-management/models-page'))
const BenchmarksPage = lazy(() => import('@/features/model-management/benchmarks-page'))
const QueryHistoryPage = lazy(() => import('@/features/query-history/query-pages').then(({ QueryHistoryPage }) => ({ default: QueryHistoryPage })))
const SavedQueriesPage = lazy(() => import('@/features/query-history/query-pages').then(({ SavedQueriesPage }) => ({ default: SavedQueriesPage })))
const ReportsPage = lazy(() => import('@/features/reports/reports-page'))
const SchemaPage = lazy(() => import('@/features/schema-explorer/schema-page'))
const GlossaryPage = lazy(() => import('@/features/semantic-layer/glossary-page'))
const AuditPage = lazy(() => import('@/features/settings/settings-pages').then(({ AuditPage }) => ({ default: AuditPage })))
const SettingsPage = lazy(() => import('@/features/settings/settings-pages').then(({ SettingsPage }) => ({ default: SettingsPage })))

export function App() {
  const session = useWorkspace((state) => state.session)
  const [ready, setReady] = useState(false)
  useEffect(() => {
    let mounted = true
    void refreshSession().catch(() => undefined).finally(() => { if (mounted) setReady(true) })
    return () => { mounted = false }
  }, [])
  if (!ready) return <div className="app-loading"><Loading label="Opening DataTalk AI…" /></div>
  if (!session) return <AuthPage />
  if (!session.user.onboarded) return <WelcomePage />
  const platformAdmin = isPlatformAdmin(session.user)
  const workspaceAdmin = isWorkspaceAdmin(session.user)

  return <Routes>
    <Route element={<Layout />}>
      <Route index element={<ChatPage />} />
      <Route path="chat/:id" element={<ChatPage />} />
      <Route path="connections" element={<Page><ConnectionsPage /></Page>} />
      <Route path="dashboards" element={<Page><DashboardsPage /></Page>} />
      <Route path="models" element={<Page><ModelsPage /></Page>} />
      <Route path="schema" element={<Page><SchemaPage /></Page>} />
      <Route path="reports" element={<Page><ReportsPage /></Page>} />
      <Route path="history" element={<Page><QueryHistoryPage /></Page>} />
      <Route path="saved" element={<Page><SavedQueriesPage /></Page>} />
      <Route path="glossary" element={<Page><GlossaryPage /></Page>} />
      <Route path="benchmarks" element={platformAdmin ? <Page><BenchmarksPage /></Page> : <Navigate to="/" replace />} />
      <Route path="audit" element={workspaceAdmin ? <Page><AuditPage /></Page> : <Navigate to="/" replace />} />
      <Route path="settings" element={<Page><SettingsPage /></Page>} />
      <Route path="*" element={<Navigate to="/" replace />} />
    </Route>
  </Routes>
}

function Page({ children }: { children: React.ReactNode }) {
  return <Suspense fallback={<div className="page-content"><Loading /></div>}>{children}</Suspense>
}
