export interface User {
  id: string
  workspaceId: string
  email: string
  displayName: string
  role: 'ADMIN' | 'ANALYST' | 'VIEWER'
  platformAdmin: boolean
}

export interface Me extends User {
  usage: { questionsToday: number; dailyLimit: number }
}

export interface Identities {
  identities: { provider: string; email: string; linkedAt: string }[]
  hasPassword: boolean
}

export interface PlatformUser {
  id: string
  email: string
  displayName: string
  providers: string[]
  createdAt: string
  lastSeenAt?: string
  enabled: boolean
  questionsToday: number
  questionsThisMonth: number
}

export interface AuthOptions {
  publicSignup: boolean
  emailSignup: boolean
  providers: ('google' | 'github')[]
  turnstileSiteKey: string | null
}

export interface Session {
  accessToken: string
  user: User
}

export type DatabaseType = 'MYSQL' | 'MONGODB'

export interface ConnectionInput {
  name: string
  type: DatabaseType
  connectionString?: string
  host?: string
  port?: number
  database: string
  username?: string
  password?: string
  uri?: string
  authDatabase?: string
  tlsMode?: string
  replicaSet?: string
  connectTimeoutSeconds?: number
  queryTimeoutSeconds?: number
  maxPoolSize?: number
  enabled: boolean
  allowedEntities: string[]
  excludedFields: string[]
}

export interface Connection extends Omit<ConnectionInput, 'password' | 'uri' | 'connectionString'> {
  id: string
  configured: boolean
  uriConfigured?: boolean
  createdAt: string
  updatedAt: string
  lastSchemaRefresh?: string
  status?: 'DISABLED' | 'UNVERIFIED' | 'CONNECTED'
  entityCount?: number
}

export interface Field {
  name: string
  dataType: string
  nullable: boolean
  sensitive?: boolean
}

export interface Entity {
  name: string
  entityType: string
  fields: Field[]
  relationships?: { field: string; targetEntity: string; targetField: string }[]
  metadata?: {
    primaryKey?: string[]
    indexes?: { name: string; fields: string[]; unique: boolean }[]
    fieldDescriptions?: Record<string, string>
    fieldOccurrences?: Record<string, number>
  }
}

export interface Schema {
  connectionId: string | null
  entities: Entity[]
}

export interface QueryResult {
  columns: string[]
  rows: Record<string, unknown>[]
  nativeQuery: string
  durationMs: number
  truncated: boolean
}

export type ChartType = 'KPI' | 'BAR' | 'HORIZONTAL_BAR' | 'LINE' | 'AREA' | 'PIE' | 'DONUT' | 'STACKED_BAR' | 'SCATTER' | 'HISTOGRAM' | 'HEATMAP' | 'TABLE'

export interface ChartSpec {
  type: ChartType
  category: string
  value: string
}

export interface AnalyticsResult {
  summary: string
  query: Record<string, unknown> | null
  result: QueryResult | null
  chart: ChartSpec | null
  model: string
  durationMs: number
  attempts: number
  promptTokens?: number
  completionTokens?: number
  clarification?: string | boolean
  queryId?: string
}

export interface Message {
  role: string
  content: string
  queryId?: string
  createdAt?: string
}

export interface Conversation {
  id: string
  title: string
  connectionId: string | null
  model?: string
  createdAt: string
  updatedAt: string
  messages?: Message[]
}

export interface QueryArtifact {
  id: string
  question: string
  summary: string
  connectionId: string
  model: string
  query: Record<string, unknown>
  chart?: ChartSpec
  durationMs: number
  createdAt: string
  rowCount: number
  truncated: boolean
}

export interface SavedQuery {
  id: string
  queryId: string
  title: string
  connectionId: string
  createdAt: string
  query: Record<string, unknown>
  chart?: ChartSpec
}

export interface Widget {
  id: string
  queryId: string
  title: string
  x: number
  y: number
  w: number
  h: number
  chart?: ChartSpec
}

export interface Dashboard {
  id: string
  title: string
  widgets: Widget[]
}

export type ReportFormat = 'CSV' | 'EXCEL' | 'PDF'
export interface Report {
  id: string
  title: string
  format: ReportFormat
  queryId: string
  createdAt: string
}

export interface Model {
  id: string
  name: string
  enabled?: boolean
  isDefault?: boolean
  baseUrl?: string
}
