import { useMutation, useQueryClient } from '@tanstack/react-query'
import { AudioLines, Bookmark, ChartNoAxesCombined, ChevronDown, ChevronUp, Database, FileText, FlaskConical, History, LayoutGrid, ListTree, LogOut, Menu, MessageCircle, Moon, Plus, ScrollText, Settings, Sun, Users, BookOpen, Cpu, X } from 'lucide-react'
import { useEffect, useState } from 'react'
import { Link, NavLink, Outlet, useLocation, useNavigate } from 'react-router-dom'
import { Brand, Failure } from '@/components/common'
import { Button } from '@/components/ui/button'
import { useConnections, useConversations, useModels } from '@/hooks/data'
import { api, json } from '@/services/api'
import { useWorkspace } from '@/stores/workspace'
import type { Conversation } from '@/types/api'

const groups = [
  { label: 'Workspace', entries: [
    { label: 'Analytics', path: '/', icon: AudioLines },
    { label: 'Dashboards', path: '/dashboards', icon: LayoutGrid },
    { label: 'Saved queries', path: '/saved', icon: Bookmark },
    { label: 'Query history', path: '/history', icon: History },
    { label: 'Reports', path: '/reports', icon: FileText },
  ] },
  { label: 'Data', entries: [
    { label: 'Connections', path: '/connections', icon: Database },
    { label: 'Schema explorer', path: '/schema', icon: ListTree },
    { label: 'Business glossary', path: '/glossary', icon: BookOpen },
  ] },
  { label: 'Administration', entries: [
    { label: 'AI models', path: '/models', icon: Cpu },
    { label: 'Benchmarks', path: '/benchmarks', icon: FlaskConical, adminOnly: true },
    { label: 'Audit logs', path: '/audit', icon: ScrollText, adminOnly: true },
    { label: 'Platform users', path: '/platform-users', icon: Users, platformOnly: true },
    { label: 'Settings', path: '/settings', icon: Settings },
  ] },
]

export default function Layout() {
  const session = useWorkspace((state) => state.session)
  const setSession = useWorkspace((state) => state.setSession)
  const connectionId = useWorkspace((state) => state.connectionId)
  const setConnectionId = useWorkspace((state) => state.setConnectionId)
  const model = useWorkspace((state) => state.model)
  const setModel = useWorkspace((state) => state.setModel)
  const theme = useWorkspace((state) => state.theme)
  const toggleTheme = useWorkspace((state) => state.toggleTheme)
  const connections = useConnections()
  const conversations = useConversations()
  const models = useModels()
  const cache = useQueryClient()
  const navigate = useNavigate()
  const location = useLocation()
  const [navigationOpen, setNavigationOpen] = useState(false)
  const [profileOpen, setProfileOpen] = useState(false)
  const [conversationSearch, setConversationSearch] = useState('')
  const enabledConnections = connections.data?.filter((item) => item.enabled) ?? []
  const availableModels = models.data?.filter((item) => item.enabled !== false) ?? []
  const selectedModel = availableModels.find((item) => item.name === model || item.id === model)
  const selectedConnection = enabledConnections.find((item) => item.id === connectionId)

  useEffect(() => {
    if (connections.data && (connectionId ? !selectedConnection : true)) {
      const first = connections.data.find((item) => item.enabled)?.id ?? ''
      if (first !== connectionId) setConnectionId(first)
    }
  }, [connections.data, connectionId, selectedConnection, setConnectionId])

  useEffect(() => {
    if (!model && availableModels.length) setModel((availableModels.find((item) => item.isDefault) ?? availableModels[0]).name)
  }, [availableModels, model, setModel])

  useEffect(() => setNavigationOpen(false), [location.pathname])

  const newConversation = useMutation({
    mutationFn: () => api<Conversation>('/conversations', json('POST', { connectionId: connectionId || null, model: model || undefined })),
    onSuccess: (conversation) => {
      void cache.invalidateQueries({ queryKey: ['conversations'] })
      navigate('/chat/' + conversation.id)
    },
  })
  const logout = useMutation({
    mutationFn: () => api<void>('/auth/logout', json('POST'), false),
    onSuccess: async () => {
      await cache.cancelQueries()
      cache.clear()
      setSession(null)
      navigate('/', { replace: true })
    },
  })

  const matchingConversations = (conversations.data ?? []).filter(({ title }) => title.toLowerCase().includes(conversationSearch.trim().toLowerCase()))
  const title = location.pathname.startsWith('/chat/') ? 'Analytics' : groups.flatMap((group) => group.entries).find((entry) => entry.path === location.pathname)?.label ?? 'Workspace'
  if (!session) return null
  const initials = session.user.displayName.trim().split(/\s+/).slice(0, 2).map((part) => part[0]?.toUpperCase()).join('')

  return (
    <div className="app-shell">
      {navigationOpen && <button className="nav-scrim" aria-label="Close navigation" onClick={() => setNavigationOpen(false)} />}
      <aside className={navigationOpen ? 'sidebar sidebar-open' : 'sidebar'} aria-label="Workspace navigation">
        <div className="sidebar-header">
          <Link to="/" aria-label="DataTalk AI home"><Brand /></Link>
          <Button className="sidebar-close" aria-label="Close navigation" size="icon" variant="ghost" onClick={() => setNavigationOpen(false)}><X size={18} /></Button>
        </div>
        <Button className="new-chat" onClick={() => newConversation.mutate()} disabled={newConversation.isPending}><Plus size={17} /> New conversation</Button>
        {newConversation.isError && <Failure error={newConversation.error} />}
        <nav className="sidebar-scroll">
          {groups.map((group) => <section className="nav-group" key={group.label} aria-label={group.label}>
            <h2>{group.label}</h2>
            {group.entries.filter((entry) => (!('adminOnly' in entry && entry.adminOnly) || session.user.role === 'ADMIN') && (!('platformOnly' in entry && entry.platformOnly) || session.user.platformAdmin)).map(({ label, path, icon: Icon }) =>
              <NavLink key={path} to={path} end className={({ isActive }) => 'nav-item' + (isActive || (path === '/' && location.pathname.startsWith('/chat/')) ? ' nav-active' : '')}>
                <Icon size={17} aria-hidden />{label}
              </NavLink>,
            )}
          </section>)}
          <section className="nav-group recent-conversations" aria-label="Conversations">
            <h2>Conversations</h2>
            {(conversations.data?.length ?? 0) > 4 && <input aria-label="Search conversations" placeholder="Search conversations" value={conversationSearch} onChange={(event) => setConversationSearch(event.target.value)} />}
            {matchingConversations.length === 0 ? <p>{conversationSearch ? 'No matches' : 'No conversations yet'}</p> : matchingConversations.map(({ id, title }) =>
              <NavLink className={({ isActive }) => 'nav-item' + (isActive ? ' nav-active' : '')} key={id} to={'/chat/' + id} title={title}><MessageCircle size={16} aria-hidden /><span>{title}</span></NavLink>)}
          </section>
        </nav>
        <div className="sidebar-footer">
          {profileOpen && <div className="profile-menu">
            <span>{session.user.email}</span>
            <Button variant="ghost" onClick={() => logout.mutate()} disabled={logout.isPending}><LogOut size={16} /> Sign out</Button>
            {logout.isError && <Failure error={logout.error} />}
          </div>}
          <button className="profile-toggle" onClick={() => setProfileOpen(!profileOpen)} aria-expanded={profileOpen}>
            <span className="avatar">{initials}</span><span className="profile-name"><strong>{session.user.displayName}</strong><small>{session.user.role.toLowerCase()}</small></span><ChevronUp size={15} aria-hidden />
          </button>
        </div>
      </aside>
      <div className="app-main">
        <header className="topbar">
          <Button className="mobile-menu" aria-label="Open navigation" size="icon" variant="ghost" onClick={() => setNavigationOpen(true)}><Menu size={20} /></Button>
          <span className="page-crumb"><ChartNoAxesCombined size={16} aria-hidden /><span>Workspace</span><span aria-hidden> / </span><strong>{title}</strong></span>
          <div className="topbar-controls">
            <label className="topbar-select" title={selectedConnection?.name ?? 'Select a database'}>
              <Database size={15} aria-hidden />
              <select aria-label="Active database" value={selectedConnection?.id ?? ''} onChange={(event) => setConnectionId(event.target.value)}>
                {!enabledConnections.length && <option value="">No database</option>}
                {enabledConnections.map((item) => <option key={item.id} value={item.id}>{item.name}</option>)}
              </select>
              {selectedConnection && <span className={'source-status' + (selectedConnection.status === 'CONNECTED' ? ' source-connected' : '')}
                role="img" aria-label={selectedConnection.status === 'CONNECTED' ? 'Connected' : 'Connection unverified'} />}
              <ChevronDown size={13} aria-hidden />
            </label>
            <label className="topbar-select model-select">
              <Cpu size={15} aria-hidden />
              <select aria-label="Active AI model" value={selectedModel?.name ?? model} onChange={(event) => setModel(event.target.value)}>
                {!selectedModel && <option value={model}>{model || 'Default model'}</option>}
                {availableModels.map((item) => <option key={item.id} value={item.name}>{item.name}</option>)}
              </select>
              <ChevronDown size={13} aria-hidden />
            </label>
            <Button variant="ghost" size="icon" aria-label={theme === 'light' ? 'Switch to dark mode' : 'Switch to light mode'} onClick={toggleTheme}>{theme === 'light' ? <Moon size={18} /> : <Sun size={18} />}</Button>
            <Button asChild variant="ghost" size="icon" className="topbar-settings" aria-label="Workspace settings"><Link to="/settings"><Settings size={17} /></Link></Button>
          </div>
        </header>
        <Outlet />
      </div>
    </div>
  )
}
