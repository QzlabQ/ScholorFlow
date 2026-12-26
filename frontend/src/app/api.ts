import { createApiClient, type ClientOptions } from '@/api/client'
import { createMockFetch } from '@/api/mock'

export function createAppClient(session: Omit<ClientOptions, 'fetch'> = {}) {
  const mode: unknown = import.meta.env.DEV && import.meta.env.VITE_API_MOCK
  if (!mode) return createApiClient(session)
  if (mode === 'success' || mode === 'expired' || mode === 'conflict' || mode === 'unavailable') {
    return createApiClient({ ...session, fetch: createMockFetch(mode) })
  }
  throw new Error('VITE_API_MOCK 仅支持 success、expired、conflict 或 unavailable。')
}
