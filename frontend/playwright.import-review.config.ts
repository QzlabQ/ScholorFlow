import { defineConfig, devices } from '@playwright/test'

export default defineConfig({
  testDir: './tests/real',
  testMatch: 'import-review.spec.ts',
  outputDir: './test-results/real-import-review',
  reporter: [['line']],
  workers: 1,
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
  use: {
    baseURL: process.env.SF_REAL_BASE_URL ?? 'https://localhost:5173',
    ignoreHTTPSErrors: true,
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
  },
})
