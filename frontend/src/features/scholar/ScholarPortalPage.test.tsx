import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, it, vi } from 'vitest'
import { createMockFetch } from '@/api/mock'
import { AppRoutes } from '@/routes/AppRoutes'

const portalId = crypto.randomUUID()
const otherId = crypto.randomUUID()
const scholarId = crypto.randomUUID()
const achievementId = crypto.randomUUID()
const source = {
  source_name: '测试来源',
  source_url: 'https://example.org/item',
  collected_at: '2026-12-01T00:00:00Z',
}

function reply(init: RequestInit | undefined, data: object, status = 200) {
  const id = new Headers(init?.headers).get('X-Request-Id')!
  return Response.json(
    { request_id: id, schema_version: '1.0', ...data },
    {
      status,
      headers: { 'X-Request-Id': id, 'X-Schema-Version': '1.0', 'Cache-Control': 'no-store' },
    },
  )
}

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})

it('访客看到公开分类、两位作者各自门户及申请入口；切换分类请求对应类型', async () => {
  const guest = createMockFetch('expired')
  const requests = vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith('/sessions/current')) return guest(url, init)
    if (url.endsWith(`/portals/${portalId}`)) {
      await new Promise((resolve) => setTimeout(resolve, 30))
      return reply(init, {
        portal_id: portalId,
        claimed: false,
        version: 2,
        visible_count: 1,
        orcid_display_status: 'missing',
        research_area_display_status: 'missing',
        updated_at: '2026-12-01T00:00:00Z',
        scholar: {
          entity_type: 'scholar',
          scholar_id: scholarId,
          portal_id: portalId,
          name: '李青',
          institutions: [],
          sources: [source],
          record_version: 1,
          updated_at: '2026-12-01T00:00:00Z',
          review_status: 'reviewed',
          visibility: 'public',
          quality_flags: [],
        },
      })
    }
    if (url.includes('/achievements'))
      return reply(init, {
        portal_id: portalId,
        total: 1,
        page: 1,
        page_size: 20,
        has_next: false,
        items: [
          {
            entity_type: 'achievement',
            achievement_id: achievementId,
            type: 'paper',
            title: '共同论文',
            year: 2025,
            authors: [
              {
                raw_name: '李青',
                position_no: 1,
                roles: [],
                portal_id: portalId,
                institutions: [],
              },
              { raw_name: '陈明', position_no: 2, roles: [], portal_id: otherId, institutions: [] },
            ],
            institutions: [],
            domains: [],
            identifiers: [],
            sources: [source],
            record_version: 1,
            updated_at: '2026-12-01T00:00:00Z',
            review_status: 'reviewed',
            visibility: 'public',
            quality_flags: [],
          },
        ],
      })
    throw new Error(`Unexpected request: ${url}`)
  })
  vi.stubEnv('VITE_API_MOCK', undefined)
  vi.stubGlobal('fetch', requests)
  render(
    <MemoryRouter initialEntries={[`/scholars/${portalId}`]}>
      <AppRoutes />
    </MemoryRouter>,
  )
  expect(await screen.findByRole('heading', { name: '李青' })).toBeTruthy()
  expect(await screen.findByText('共同论文')).toBeTruthy()
  expect((await screen.findByRole('link', { name: '申请认领' })).getAttribute('href')).toContain(
    portalId,
  )
  expect(screen.getByRole('link', { name: '陈明' }).getAttribute('href')).toBe(
    `/scholars/${otherId}`,
  )
  fireEvent.click(screen.getByRole('button', { name: '论文' }))
  await waitFor(() =>
    expect(requests.mock.calls.some(([url]) => String(url).includes('type=paper'))).toBe(true),
  )
})
