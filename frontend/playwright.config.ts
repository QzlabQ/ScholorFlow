import { defineConfig, devices } from '@playwright/test'

const runId = process.env.SF_E2E_RUN_ID ?? 'manual'
const port = Number(process.env.PLAYWRIGHT_PORT ?? '5183')
const secure = process.env.PLAYWRIGHT_HTTPS === '1'
const host = secure ? 'localhost' : '127.0.0.1'
const origin = `${secure ? 'https' : 'http'}://${host}:${port}`

export default defineConfig({
  testDir: './tests/e2e',
  outputDir: `./test-results/${runId}`,
  fullyParallel: false,
  workers: 1,
  reporter: [['line']],
  projects: [
    { name: 'chromium', use: { ...devices['Desktop Chrome'] } },
    { name: 'firefox', use: { ...devices['Desktop Firefox'] } },
    { name: 'webkit', use: { ...devices['Desktop Safari'] } },
    { name: 'mobile-chromium', use: { ...devices['Pixel 7'] } },
  ],
  use: {
    baseURL: origin,
    ignoreHTTPSErrors: secure,
    trace: 'off',
    screenshot: 'only-on-failure',
    video: 'off',
  },
  webServer: {
    command: `npm run ${secure ? 'dev:https' : 'dev'} -- --host ${host} --port ${port} --strictPort`,
    url: origin,
    ignoreHTTPSErrors: secure,
    reuseExistingServer: false,
    timeout: 120_000,
  },
})
