import { fileURLToPath } from 'node:url'
import tailwindcss from '@tailwindcss/vite'
import react from '@vitejs/plugin-react'
import { defineConfig } from 'vitest/config'
import { apiResponses } from './scripts/api-responses.js'
import { devServer } from './scripts/dev-server.js'

export default defineConfig((env) => ({
  plugins: [react(), tailwindcss(), apiResponses()],
  resolve: { alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) } },
  server: devServer(env),
  // 会话恢复会在首屏加载请求客户端，单独缓存由 OpenAPI 生成的校验代码。
  build: {
    rolldownOptions: {
      output: {
        codeSplitting: { groups: [{ name: 'api-responses', test: /virtual:api-responses/ }] },
      },
    },
  },
  preview: { host: '127.0.0.1', port: 5174 },
  test: {
    environment: 'jsdom',
    include: ['src/**/*.test.{ts,tsx}', 'scripts/**/*.test.ts'],
    coverage: {
      provider: 'v8',
      include: ['src/**/*.{ts,tsx}'],
      exclude: ['src/main.tsx', 'src/api/generated/**', '**/*.test.{ts,tsx}', '**/*.d.ts'],
      thresholds: { lines: 75, branches: 65 },
    },
  },
}))
