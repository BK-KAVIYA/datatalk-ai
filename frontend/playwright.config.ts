import { defineConfig, devices } from '@playwright/test'

const baseURL = 'http://localhost:4174'

export default defineConfig({
  testDir: './e2e',
  use: { baseURL, trace: 'retain-on-failure' },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
  webServer: {
    command: 'npm run dev -- --host localhost --port 4174 --strictPort',
    url: baseURL,
    timeout: 60_000,
  },
})
