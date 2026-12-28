import type { Page } from '@playwright/test'
import type { components } from '../../src/api/generated/schema'

// 账号和工作区测试从公开检索进入，同一组条件返回固定快照。
export async function mockPublicSearch(page: Page) {
  const snapshot = crypto.randomUUID()
  const updated = '2026-11-15T09:30:00+08:00'
  const items: components['schemas']['Work'][] = ['图谱构建', '图谱检索'].map((title) => ({
    entity_type: 'achievement',
    achievement_id: crypto.randomUUID(),
    type: 'paper',
    title,
    year: 2026,
    authors: [],
    institutions: [],
    domains: [],
    identifiers: [],
    sources: [
      { source_name: '测试书目', source_url: 'https://example.org/', collected_at: updated },
    ],
    record_version: 1,
    updated_at: updated,
    review_status: 'reviewed',
    visibility: 'public',
    quality_flags: [],
  }))
  await page.route(/\/api\/v1\/(search|suggestions)\?/, (route) => {
    const request = route.request()
    if (request.method() !== 'GET') return route.fallback()
    const id = request.headers()['x-request-id'] ?? ''
    const headers = { 'X-Request-Id': id, 'X-Schema-Version': '1.0', 'Cache-Control': 'no-store' }
    const meta = { request_id: id, schema_version: '1.0' as const }
    if (new URL(request.url()).pathname.endsWith('/suggestions'))
      return route.fulfill({ headers, json: { ...meta, items: [] } })
    const json: components['schemas']['SearchPage'] = {
      ...meta,
      items,
      total: items.length,
      page: 1,
      page_size: 20,
      has_next: false,
      entity_type: 'achievement',
      facets: {
        type: [{ key: 'paper', label: '论文', count: items.length }],
        year: [],
        institution_id: [],
        domain_id: [],
      },
      snapshot_token: snapshot,
      index_version: 'mock-1',
      visibility_changed: false,
      updated_at: updated,
    }
    return route.fulfill({ headers, json })
  })
  return snapshot
}
