import { defineConfig, devices } from '@playwright/test'

const baseURL = process.env.SF_REAL_BASE_URL ?? 'https://localhost:5173'
if (new URL(baseURL).hostname !== 'localhost' || new URL(baseURL).protocol !== 'https:') {
  throw new Error('真实服务联调只允许本机 HTTPS 入口')
}

export default defineConfig({
  testDir: './tests/real',
  timeout: 90_000,
  workers: 1,
  reporter: [['line']],
  use: {
    ...devices['Desktop Chrome'],
    baseURL,
    ignoreHTTPSErrors: true,
    trace: 'off',
    screenshot: 'only-on-failure',
    video: 'off',
  },
})
