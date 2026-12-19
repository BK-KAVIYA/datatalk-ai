import { expect, test, type Page, type Route } from '@playwright/test'

const timestamp = '2026-01-15T00:00:00Z'
const session = {
  accessToken: 'test-session',
  user: { id: 'user-1', workspaceId: 'workspace-1', email: 'analyst@example.com', displayName: 'Demo Analyst', role: 'ADMIN', platformAdmin: false },
}
const source = {
  id: 'sales', name: 'Sales database', enabled: true, type: 'MYSQL', database: 'sales', host: 'demo-mysql',
  configured: true, status: 'CONNECTED', entityCount: 1, lastSchemaRefresh: timestamp,
}
const model = { id: 'model', name: 'gemma4:26b', enabled: true, isDefault: true }
const question = 'Show sales by region.'
const conversation = { id: 'conversation-1', title: question, connectionId: source.id, model: model.name, messages: [] }
const summary = 'North led all regions with 170 in sales.'
const result = {
  queryId: 'query-1', summary, model: model.name, durationMs: 120, attempts: 1,
  query: { entity: 'sales' },
  chart: { type: 'BAR', category: 'region', value: 'revenue' },
  result: {
    columns: ['region', 'revenue'], rows: [{ region: 'North', revenue: 170 }, { region: 'South', revenue: 120 }],
    nativeQuery: 'SELECT region, SUM(revenue) AS revenue FROM sales GROUP BY region', durationMs: 8, truncated: false,
  },
}

const defaultOptions = { publicSignup: false, emailSignup: false, providers: [] as string[], turnstileSiteKey: null as string | null }

interface WorkspaceOptions {
  signedIn?: boolean; connections?: typeof source[]; options?: typeof defaultOptions; signup?: (route: Route) => Promise<void>
  platformAdmin?: boolean; usage?: { questionsToday: number; dailyLimit: number }
  identities?: { provider: string; email: string; linkedAt: string }[]; hasPassword?: boolean
}

async function workspace(page: Page, { signedIn = true, connections = [source], options = defaultOptions, signup, platformAdmin = false, usage = { questionsToday: 0, dailyLimit: 0 }, identities = [], hasPassword = true }: WorkspaceOptions = {}) {
  const available = [...connections]
  const account = { ...session, user: { ...session.user, platformAdmin } }
  const linked = [...identities]
  const platformUsers = [{ id: 'user-9', email: 'other@example.com', displayName: 'Other Person', providers: ['github'], createdAt: timestamp, lastSeenAt: timestamp, enabled: true, questionsToday: 3, questionsThisMonth: 12 }]
  const members = [session.user]
  await page.route('**/api/v1/**', async (route) => {
    const path = new URL(route.request().url()).pathname.replace('/api/v1', '')
    const method = route.request().method()
    const respond = (json: unknown) => route.fulfill({ json })
    if (path === '/auth/refresh') return signedIn ? respond(account) : route.fulfill({ status: 401 })
    if (path === '/auth/me') return respond({ ...account.user, usage })
    if (path === '/auth/identities' && method === 'GET') return respond({ identities: linked, hasPassword })
    if (path.startsWith('/auth/identities/') && method === 'DELETE') {
      if (!hasPassword && linked.length <= 1) return route.fulfill({ status: 409, json: { code: 'CONFLICT', message: 'Keep at least one way to sign in.' } })
      linked.splice(linked.findIndex((item) => item.provider === path.split('/').pop()), 1)
      return route.fulfill({ status: 204 })
    }
    if (path.startsWith('/auth/oauth2/link/') && method === 'POST') return respond({ url: '/oauth-start/' + path.split('/').pop() })
    if (path === '/auth/account' && method === 'DELETE') {
      expect(route.request().postDataJSON()).toEqual({ confirmEmail: session.user.email })
      signedIn = false
      return route.fulfill({ status: 204 })
    }
    if (path === '/admin/users' && method === 'GET') return respond(platformUsers)
    if (path === '/admin/users/user-9/enabled' && method === 'PUT') {
      platformUsers[0].enabled = route.request().postDataJSON().enabled
      return respond({ id: 'user-9', enabled: platformUsers[0].enabled })
    }
    if (path === '/auth/setup') return respond({ required: false })
    if (path === '/auth/options') return respond(options)
    if (path === '/auth/signup' && signup) return signup(route)
    if (path === '/auth/signup') {
      expect(route.request().postDataJSON()).toEqual({ email: 'new@example.com', password: 'a-long-password-1', displayName: 'New User', captchaToken: 'test-token' })
      return route.fulfill({ status: 201, json: session })
    }
    if (path === '/auth/login') {
      if (route.request().postDataJSON().password === 'demo-password') return respond(session)
      return route.fulfill({ status: 401, json: { message: 'Invalid email or password.' } })
    }
    if (path === '/workspace/users' && method === 'GET') return respond(members)
    if (path === '/workspace/users' && method === 'POST') {
      const { email, displayName, role } = route.request().postDataJSON()
      const member = { ...session.user, id: 'user-2', email, displayName, role }
      members.push(member)
      return respond(member)
    }
    if (path === '/workspace/users/user-2/role' && method === 'PUT') {
      members[1].role = route.request().postDataJSON().role
      return respond(members[1])
    }
    if (path === '/connections' && method === 'GET') return respond(available)
    if (path === '/connections' && method === 'POST') {
      expect(route.request().postDataJSON()).toMatchObject({ name: source.name, database: 'sales', host: 'demo-mysql' })
      available.push(source)
      return respond(source)
    }
    if (path === '/connections/test') return respond({ ok: true, message: 'Connection succeeded.' })
    if (path === '/connections/sales/test') return respond({ ok: false, message: 'The database could not be reached.' })
    if (path === '/connections/sales/schema') return respond({
      connectionId: source.id,
      entities: [{
        name: 'orders', entityType: 'TABLE', fields: [
          { name: 'region', dataType: 'VARCHAR', nullable: false },
          { name: 'revenue', dataType: 'DECIMAL', nullable: false },
        ],
        metadata: { fieldDescriptions: { revenue: 'Total sales amount' }, indexes: [{ name: 'orders_region_idx', fields: ['region'], unique: false }] },
      }],
    })
    if (path === '/models') return respond([model])
    if (path === '/conversations' && method === 'GET') return respond([])
    if (path === '/conversations' && method === 'POST') return respond(conversation)
    if (path === '/conversations/' + conversation.id) return respond({
      ...conversation, messages: [
        { role: 'USER', content: question }, { role: 'ASSISTANT', content: summary, queryId: result.queryId },
      ],
    })
    if (path === '/reports/generate') {
      expect(route.request().postDataJSON()).toEqual({ queryId: result.queryId, format: 'CSV' })
      return respond({ id: 'report-1', title: 'Sales by region', format: 'CSV', queryId: result.queryId, createdAt: timestamp })
    }
    if (path === '/reports/report-1/download') return route.fulfill({
      contentType: 'text/csv', body: 'region,revenue\nNorth,170\nSouth,120\n',
    })
    throw new Error('Unexpected API request: ' + method + ' ' + path)
  })
}

test('signs in, shows authentication errors, and remembers dark mode', async ({ page }) => {
  await workspace(page, { signedIn: false })
  await page.goto('/')
  await page.getByLabel('Email', { exact: true }).fill(session.user.email)
  await page.getByLabel('Password', { exact: true }).fill('wrong')
  await page.getByRole('button', { name: 'Sign in' }).click()
  await expect(page.getByRole('alert')).toHaveText('Invalid email or password.')
  await page.getByLabel('Password', { exact: true }).fill('demo-password')
  await page.getByRole('button', { name: 'Sign in' }).click()
  await expect(page.getByRole('heading', { name: 'Talk to your data.' })).toBeVisible()
  await page.getByRole('button', { name: 'Switch to dark mode' }).click()
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark')
  await page.reload()
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark')
})

test('adds a connection, checks its settings, and reports a failed saved test', async ({ page }) => {
  await workspace(page, { connections: [] })
  await page.goto('/connections')
  await expect(page.getByText('No database connections')).toBeVisible()
  await page.getByRole('button', { name: 'Add connection' }).first().click()
  await page.getByLabel('Connection name').fill(source.name)
  await page.getByLabel('Database name').fill('sales')
  await page.getByLabel('Host', { exact: true }).fill('demo-mysql')
  await page.getByRole('button', { name: 'Test settings' }).click()
  await expect(page.getByRole('status')).toHaveText('Connection succeeded.')
  await page.getByRole('button', { name: 'Access policies' }).click()
  await page.getByRole('button', { name: 'Save connection' }).click()
  await expect(page.getByRole('heading', { name: source.name })).toBeVisible()
  await page.getByRole('button', { name: 'Test ' + source.name }).click()
  await expect(page.getByRole('alert')).toHaveText('The database could not be reached.')
  await expect(page.getByText('Unavailable', { exact: true })).toBeVisible()
})

test('loads and searches the database schema', async ({ page }) => {
  await workspace(page)
  let releaseSchema: () => void = () => {}
  const pending = new Promise<void>((resolve) => { releaseSchema = resolve })
  await page.route('**/connections/sales/schema', async (route) => {
    await pending
    await route.fallback()
  })
  await page.goto('/schema')
  await expect(page.getByRole('status')).toHaveText('Discovering database schema…')
  releaseSchema()
  await expect(page.getByRole('heading', { name: 'orders' })).toBeVisible()
  await expect(page.getByText('orders_region_idx')).toBeVisible()
  await page.getByLabel('Search tables and fields').fill('revenue')
  await expect(page.getByRole('rowheader', { name: 'revenue' })).toBeVisible()
  await expect(page.getByRole('rowheader', { name: 'region' })).toHaveCount(0)
  await expect(page.getByRole('cell', { name: 'Total sales amount' })).toBeVisible()
})

test('creates a member and updates their role', async ({ page }) => {
  await workspace(page)
  await page.goto('/settings')
  await page.getByRole('button', { name: 'Add member' }).click()
  await page.getByLabel('Display name').fill('Report Analyst')
  await page.getByLabel('Email', { exact: true }).fill('reports@example.com')
  await page.getByLabel('Password').fill('fixture-password')
  await page.getByRole('button', { name: 'Create member' }).click()
  await expect(page.getByRole('rowheader', { name: 'Report Analyst' })).toBeVisible()
  await page.getByLabel('Role for Report Analyst').selectOption('VIEWER')
  await page.getByRole('button', { name: 'Save role' }).click()
  await expect(page.getByLabel('Role for Report Analyst')).toHaveValue('VIEWER')
  await expect(page.getByRole('button', { name: 'Save role' })).toBeDisabled()
})

test('renders streamed analytics results, query details, charts, and an export', async ({ page }) => {
  await workspace(page)
  let finishRequest: () => void = () => {}
  const pending = new Promise<void>((resolve) => { finishRequest = resolve })
  await page.route('**/chat/stream', async (route) => {
    expect(route.request().postDataJSON()).toMatchObject({ conversationId: conversation.id, connectionId: source.id, model: model.name, question })
    await pending
    await route.fulfill({
      contentType: 'text/event-stream',
      body: 'event: progress\ndata: {"message":"Executing query"}\n\nevent: result\ndata: ' + JSON.stringify(result) + '\n\n',
    })
  })
  await page.goto('/')
  await page.getByLabel('Ask a question').fill(question)
  await page.getByRole('button', { name: 'Send question' }).click()
  await expect(page.getByRole('status')).toHaveText('Understanding your question…')
  finishRequest()
  await expect(page.getByText(summary)).toBeVisible()
  await page.getByRole('tab', { name: 'Data table' }).click()
  await expect(page.getByRole('cell', { name: '170' })).toBeVisible()
  await page.getByRole('tab', { name: 'Chart', exact: true }).click()
  await expect(page.getByRole('img', { name: /North.*South/ }).locator('canvas')).toBeVisible()
  await page.getByRole('tab', { name: 'Query', exact: true }).click()
  await expect(page.getByText('Generated query', { exact: true })).toBeVisible()
  await expect(page.getByRole('textbox', { name: 'Generated SQL' })).toBeAttached()
  const download = page.waitForEvent('download')
  await page.getByRole('button', { name: 'Export', exact: true }).click()
  expect((await download).suggestedFilename()).toBe('Sales by region.csv')
})

test.describe('public sign-up', () => {
  const publicOptions = { publicSignup: true, emailSignup: true, providers: ['github', 'google'], turnstileSiteKey: 'site-key' }
  async function stubTurnstile(page: Page, counted = false) {
    await page.route('https://challenges.cloudflare.com/turnstile/v0/api.js*', (route) => route.fulfill({
      contentType: 'text/javascript',
      body: counted
        ? "window.__n = 0; window.turnstile = { render: (el, opts) => { opts.callback('test-token-' + (++window.__n)); return 'id' }, remove() {}, reset() {} }"
        : "window.turnstile = { render: (el, opts) => { opts.callback('test-token'); return 'id' }, remove() {}, reset() {} }",
    }))
  }

  test('showsProviderButtonsFromOptions', async ({ page }) => {
    await workspace(page, { signedIn: false, options: { ...publicOptions, emailSignup: false } })
    await page.goto('/')
    await expect(page.getByRole('button', { name: 'Continue with Google' })).toBeVisible()
    await expect(page.getByRole('button', { name: 'Continue with GitHub' })).toBeVisible()
    await expect(page.getByRole('tab', { name: 'Create account' })).toHaveCount(0)
    const navigated = page.waitForRequest('**/api/v1/auth/oauth2/authorization/google', { timeout: 5000 }).catch(() => null)
    await page.route('**/api/v1/auth/oauth2/authorization/google', (route) => route.fulfill({ contentType: 'text/html', body: 'ok' }))
    await page.getByRole('button', { name: 'Continue with Google' }).click()
    expect(await navigated).not.toBeNull()
  })

  test('createAccountTabPostsSignup', async ({ page }) => {
    await stubTurnstile(page)
    await workspace(page, { signedIn: false, options: publicOptions })
    await page.goto('/')
    await page.getByRole('tab', { name: 'Create account' }).click()
    await page.getByLabel('Display name').fill('New User')
    await page.getByLabel('Email', { exact: true }).fill('new@example.com')
    await page.getByLabel('Password', { exact: true }).fill('a-long-password-1')
    await page.getByRole('button', { name: 'Create account' }).click()
    await expect(page.getByRole('heading', { name: 'Talk to your data.' })).toBeVisible()
    await expect(page.getByRole('button', { name: 'Switch to dark mode' })).toBeVisible()
  })

  test('showsErrorFromQuery', async ({ page }) => {
    await workspace(page, { signedIn: false })
    await page.goto('/login?error=email_in_use')
    await expect(page.getByRole('alert')).toHaveText('An account with this email already exists. Sign in with the method you used before.')
  })

  test('completesOauthSignIn', async ({ page }) => {
    await workspace(page)
    await page.goto('/auth/complete')
    await expect(page).toHaveURL(/\/$/)
    await expect(page.getByRole('button', { name: 'Switch to dark mode' })).toBeVisible()
  })

  test('failedOauthCompletionShowsError', async ({ page }) => {
    await workspace(page, { signedIn: false })
    await page.goto('/auth/complete')
    await expect(page.getByRole('alert')).toHaveText('Sign-in failed. Please try again.')
  })

  test('resetsTurnstileAfterFailedSignup', async ({ page }) => {
    await stubTurnstile(page, true)
    const tokens: string[] = []
    await workspace(page, {
      signedIn: false, options: publicOptions,
      signup: async (route) => {
        tokens.push(route.request().postDataJSON().captchaToken)
        if (tokens.length === 1) return route.fulfill({ status: 409, json: { message: 'Conflict.' } })
        return route.fulfill({ status: 201, json: session })
      },
    })
    await page.goto('/')
    await page.getByRole('tab', { name: 'Create account' }).click()
    await page.getByLabel('Display name').fill('New User')
    await page.getByLabel('Email', { exact: true }).fill('new@example.com')
    await page.getByLabel('Password', { exact: true }).fill('a-long-password-1')
    await page.getByRole('button', { name: 'Create account' }).click()
    await expect(page.getByRole('alert')).toBeVisible()
    await page.getByRole('button', { name: 'Create account' }).click()
    await expect(page.getByRole('heading', { name: 'Talk to your data.' })).toBeVisible()
    expect(tokens).toEqual(['test-token-1', 'test-token-2'])
  })
})

test.describe('public accounts', () => {
  const publicOptions = { publicSignup: true, emailSignup: true, providers: ['github', 'google'], turnstileSiteKey: null }
  const linkedGithub = { provider: 'github', email: 'analyst@example.com', linkedAt: timestamp }

  async function ask(page: Page) {
    await page.goto('/')
    await page.getByLabel('Ask a question').fill(question)
    await page.getByRole('button', { name: 'Send question' }).click()
  }

  test('usageIndicatorShowsCounts', async ({ page }) => {
    await workspace(page, { usage: { questionsToday: 7, dailyLimit: 50 } })
    await page.goto('/')
    await expect(page.getByText('7 of 50 questions today')).toBeVisible()
  })

  test('usageIndicatorHiddenWhenUnlimited', async ({ page }) => {
    await workspace(page)
    await page.goto('/')
    await expect(page.getByLabel('Ask a question')).toBeVisible()
    await expect(page.getByText(/questions today/)).toHaveCount(0)
  })

  test('quotaExceededShowsMessage', async ({ page }) => {
    await workspace(page, { usage: { questionsToday: 50, dailyLimit: 50 } })
    const message = "You've used today's 50 questions. The limit resets at 00:00 UTC."
    await page.route('**/chat/stream', (route) => route.fulfill({ status: 429, json: { code: 'QUOTA_EXCEEDED', message } }))
    await ask(page)
    await expect(page.getByRole('alert')).toHaveText(message)
  })

  test('requestInProgressShowsMessage', async ({ page }) => {
    await workspace(page)
    await page.route('**/chat/stream', (route) => route.fulfill({ status: 429, json: { code: 'REQUEST_IN_PROGRESS', message: 'You already have a question running.' } }))
    await ask(page)
    await expect(page.getByRole('alert')).toHaveText('You already have a question running.')
  })

  test('linkProviderNavigatesToStartUrl', async ({ page }) => {
    await workspace(page, { options: publicOptions, identities: [linkedGithub] })
    await page.route('**/oauth-start/google', (route) => route.fulfill({ contentType: 'text/html', body: '<p>provider start</p>' }))
    await page.goto('/settings')
    await expect(page.getByRole('button', { name: 'Unlink GitHub' })).toBeVisible()
    await expect(page.getByText('Password', { exact: true })).toBeVisible()
    await page.getByRole('button', { name: 'Link Google' }).click()
    await expect(page).toHaveURL(/\/oauth-start\/google$/)
  })

  test('unlinkShowsConflictMessage', async ({ page }) => {
    await workspace(page, { options: publicOptions, identities: [linkedGithub], hasPassword: false })
    await page.goto('/settings')
    await page.getByRole('button', { name: 'Unlink GitHub' }).click()
    await expect(page.getByRole('alert')).toHaveText('Keep at least one way to sign in.')
  })

  test('unlinkRemovesProvider', async ({ page }) => {
    await workspace(page, { options: publicOptions, identities: [linkedGithub] })
    await page.goto('/settings?linked=github')
    await expect(page.getByText('GitHub account linked.')).toBeVisible()
    await page.getByRole('button', { name: 'Unlink GitHub' }).click()
    await expect(page.getByRole('button', { name: 'Link GitHub' })).toBeVisible()
  })

  test('accountSectionsHiddenWithoutPublicSignup', async ({ page }) => {
    await workspace(page)
    await page.goto('/settings')
    await expect(page.getByRole('heading', { name: 'Appearance' })).toBeVisible()
    await expect(page.getByRole('heading', { name: 'Sign-in methods' })).toHaveCount(0)
    await expect(page.getByRole('heading', { name: 'Delete account' })).toHaveCount(0)
  })

  test('deleteAccountRequiresEmail', async ({ page }) => {
    await workspace(page, { options: publicOptions })
    await page.goto('/settings')
    await page.getByRole('button', { name: 'Delete account' }).click()
    const confirm = page.getByRole('button', { name: 'Permanently delete account' })
    await expect(confirm).toBeDisabled()
    await page.getByLabel('Type your email to confirm').fill('wrong@example.com')
    await expect(confirm).toBeDisabled()
    await page.getByLabel('Type your email to confirm').fill(session.user.email)
    await confirm.click()
    await expect(page.getByRole('heading', { name: /sign in|welcome|DataTalk/i }).first()).toBeVisible()
    await expect(page.getByRole('link', { name: 'Settings' })).toHaveCount(0)
  })

  test('deleteAccountHiddenForPlatformAdmin', async ({ page }) => {
    await workspace(page, { options: publicOptions, platformAdmin: true })
    await page.goto('/settings')
    await expect(page.getByRole('heading', { name: 'Sign-in methods' })).toBeVisible()
    await expect(page.getByRole('heading', { name: 'Delete account' })).toHaveCount(0)
  })

  test('platformUsersHiddenForNonAdmins', async ({ page }) => {
    await workspace(page)
    await page.goto('/platform-users')
    await expect(page).toHaveURL(/\/$/)
    await expect(page.getByRole('link', { name: 'Platform users' })).toHaveCount(0)
  })

  test('platformAdminCanDisableUser', async ({ page }) => {
    await workspace(page, { platformAdmin: true })
    await page.goto('/')
    await page.getByRole('link', { name: 'Platform users' }).click()
    await expect(page.getByRole('cell', { name: 'other@example.com' })).toBeVisible()
    await expect(page.getByRole('cell', { name: '12' })).toBeVisible()
    await page.getByRole('button', { name: 'Disable Other Person' }).click()
    await expect(page.getByRole('button', { name: 'Enable Other Person' })).toBeVisible()
  })
})
