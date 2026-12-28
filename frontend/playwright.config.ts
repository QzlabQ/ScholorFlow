import { defineConfig, devices } from '@playwright/test'

const runId = process.env.SF_E2E_RUN_ID ?? 'manual'

export default defineConfig({
  testDir: './tests/e2e',
  outputDir: `./test-results/${runId}`,
  fullyParallel: false,
  workers: 1,
  reporter: [['line']],
  use: {
    ...devices['Desktop Chrome'],
    baseURL: 'http://127.0.0.1:5183',
    trace: 'off',
    screenshot: 'off',
    video: 'off',
  },
  webServer: {
    command: 'npm run dev -- --host 127.0.0.1 --port 5183 --strictPort',
    url: 'http://127.0.0.1:5183',
    reuseExistingServer: false,
    timeout: 120_000,
  },
})
