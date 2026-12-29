import { defineConfig, devices } from '@playwright/test'

export default defineConfig({
  testDir: './tests/real',
  testMatch: 'search.spec.ts',
  outputDir: './test-results/real-search',
  reporter: [['line']],
  workers: 1,
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
  use: {
    baseURL: 'https://localhost:5173',
    ignoreHTTPSErrors: true,
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
  },
})
