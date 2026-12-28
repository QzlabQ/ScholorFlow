import { expect, it } from 'vitest'
import type { components } from './generated/schema'
import { mockNetwork } from './mockStatistics'

type Work = components['schemas']['Work']
const a = '00000000-0000-4000-8000-000000000011'
const b = '00000000-0000-4000-8000-000000000012'
const c = '00000000-0000-4000-8000-000000000013'

function paper(id: string, authors = [a, b]): Work {
  return {
    entity_type: 'achievement',
    achievement_id: id,
    type: 'paper',
    title: '合著论文',
    visibility: 'public',
    year: 2026,
    domains: [],
    institutions: [],
    authors: authors.map((scholar_id, index) => ({
      scholar_id,
      raw_name: scholar_id,
      position_no: index + 1,
      roles: [],
      institutions: [],
    })),
    identifiers: [],
    sources: [],
    record_version: 1,
    updated_at: '2026-11-15T00:00:00Z',
    review_status: 'reviewed',
    quality_flags: [],
  }
}

it('T-27 同一论文重复来源只贡献一次边权，两篇不同论文贡献两次', () => {
  const first = paper('00000000-0000-4000-8000-000000000001')
  const once = mockNetwork(new URL('https://example.org/statistics/collaborations'), [first, first])
  expect(once.sample_count).toBe(1)
  expect(once.edges).toEqual([{ first_id: a, second_id: b, weight: 1 }])
  const twice = mockNetwork(new URL('https://example.org/statistics/collaborations?min_weight=2'), [
    first,
    paper('00000000-0000-4000-8000-000000000002'),
  ])
  expect(twice.sample_count).toBe(2)
  expect(twice.edges[0]?.weight).toBe(2)
})

it('学者条件筛选论文，节点限制与最低权重标明截断', () => {
  const works = [paper('00000000-0000-4000-8000-000000000001', [a, b, c])]
  const byAuthor = mockNetwork(
    new URL(`https://example.org/statistics/collaborations?author_id=${a}`),
    works,
  )
  expect(byAuthor.edges).toHaveLength(3)
  expect(byAuthor.sample_count).toBe(1)
  const limited = mockNetwork(
    new URL('https://example.org/statistics/collaborations?node_limit=2'),
    works,
  )
  expect(limited.nodes).toHaveLength(2)
  expect(limited.edges).toHaveLength(1)
  expect(limited.truncated).toBe(true)
  const empty = mockNetwork(
    new URL('https://example.org/statistics/collaborations?min_weight=2'),
    works,
  )
  expect(empty.edges).toEqual([])
  expect(empty.truncated).toBe(true)
})
