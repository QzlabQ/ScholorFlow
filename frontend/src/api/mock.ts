import { isProfileEdit } from 'virtual:api-responses'
import type { components } from './generated/schema'
import { mockNetwork, mockStatistics } from './mockStatistics'

export type MockScenario = 'success' | 'expired' | 'conflict' | 'unavailable'
type Schema = components['schemas']
type Payload =
  | Schema['CsrfToken']
  | Schema['Session']
  | Schema['AccountResult']
  | Schema['SearchPage']
  | Schema['Suggestions']
  | Schema['Statistics']
  | Schema['Ranking']
  | Schema['Network']
  | Schema['WorkDetail']
  | Schema['ScholarDetail']
  | Schema['InstitutionDetail']
  | Schema['Problem']

const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/
const snapshot = '00000000-0000-4000-8000-000000000099'
const workTypes: Schema['Work']['type'][] = ['paper', 'project', 'patent', 'award']
const institutionOne = '00000000-0000-4000-8000-000000000021'
const institutionTwo = '00000000-0000-4000-8000-000000000022'
const scholarOne = '00000000-0000-4000-8000-000000000011'
const scholarTwo = '00000000-0000-4000-8000-000000000012'
const portalOne = '00000000-0000-4000-8000-000000000031'
const sampleSource: Schema['PublicSource'] = {
  source_name: '模拟公开名录',
  source_url: 'https://example.org/public-record',
  collected_at: '2026-11-15T09:30:00+08:00',
  license_note: '公开资料示例',
}

const institutions: Schema['Institution'][] = [
  {
    entity_type: 'institution',
    institution_id: institutionOne,
    name: '青禾大学',
    aliases: ['青禾理工学院'],
    sources: [
      {
        source_name: '模拟机构名录',
        source_url: 'https://example.org/institutions/21',
        collected_at: '2026-11-15T09:30:00+08:00',
        license_note: '公开目录',
        published_on: '2026-11-14',
        verified_at: '2026-11-15T10:00:00+08:00',
      },
    ],
    record_version: 4,
    updated_at: '2026-11-15T10:00:00+08:00',
    review_status: 'reviewed',
    visibility: 'public',
    quality_flags: [],
  },
  {
    entity_type: 'institution',
    institution_id: institutionTwo,
    name: '海岚研究院',
    aliases: [],
    parent_id: institutionOne,
    sources: [sampleSource],
    record_version: 2,
    updated_at: '2026-10-20T10:00:00+08:00',
    review_status: 'reviewed',
    visibility: 'public',
    quality_flags: [],
  },
]

const scholars: Schema['Scholar'][] = [
  {
    entity_type: 'scholar',
    scholar_id: scholarOne,
    name: '林晓宁',
    orcid: '0000-0002-1825-0097',
    portal_id: portalOne,
    institutions: [{ id: institutionOne, name: '青禾大学' }],
    research_area: '学术数据组织与检索',
    sources: [
      {
        source_name: '模拟公开资料',
        source_url: 'https://example.org/scholars/11',
        collected_at: '2026-11-15T09:30:00+08:00',
        license_note: '允许公开的资料',
      },
    ],
    record_version: 5,
    updated_at: '2026-11-15T09:30:00+08:00',
    review_status: 'reviewed',
    visibility: 'public',
    quality_flags: [],
  },
  {
    entity_type: 'scholar',
    scholar_id: scholarTwo,
    name: '陈之远',
    institutions: [],
    sources: [sampleSource],
    record_version: 3,
    updated_at: '2026-10-05T09:30:00+08:00',
    review_status: 'reviewed',
    visibility: 'public',
    quality_flags: [],
  },
]

const works: Schema['Work'][] = [
  {
    entity_type: 'achievement',
    achievement_id: '00000000-0000-4000-8000-000000000001',
    type: 'paper',
    title: '面向学术文献的知识图谱构建与检索方法',
    year: 2026,
    authors: [
      {
        raw_name: '林晓宁',
        position_no: 1,
        roles: ['写作'],
        scholar_id: scholarOne,
        portal_id: portalOne,
        institutions: [{ id: institutionOne, name: '青禾大学' }],
      },
      {
        raw_name: '陈之远',
        position_no: 2,
        roles: ['研究'],
        scholar_id: scholarTwo,
        institutions: [],
      },
    ],
    institutions: [{ id: institutionOne, name: '青禾大学' }],
    domains: [{ id: '00000000-0000-4000-8000-000000000041', name: '计算机与信息科学' }],
    identifiers: ['10.1000/example.1'],
    abstract: '本研究整理公开学术资料，改善跨库检索的一致性。',
    keywords: ['知识图谱', '学术检索'],
    sources: [
      {
        source_name: '模拟书目',
        source_url: 'https://example.org/works/1',
        collected_at: '2026-11-15T09:30:00+08:00',
        published_on: '2026-06-01',
        verified_at: '2026-11-15T09:30:00+08:00',
        license_note: '示例许可摘要',
      },
    ],
    record_version: 7,
    updated_at: '2026-11-15T09:30:00+08:00',
    review_status: 'reviewed',
    visibility: 'public',
    quality_flags: [],
  },
  {
    entity_type: 'achievement',
    achievement_id: '00000000-0000-4000-8000-000000000002',
    type: 'project',
    title: '开放学术数据的组织与共享',
    year: 2025,
    authors: [
      {
        raw_name: '林晓宁',
        position_no: 1,
        roles: ['负责人'],
        scholar_id: scholarOne,
        portal_id: portalOne,
        institutions: [{ id: institutionTwo, name: '海岚研究院' }],
      },
    ],
    institutions: [{ id: institutionTwo, name: '海岚研究院' }],
    domains: [{ id: '00000000-0000-4000-8000-000000000042', name: '数字人文' }],
    identifiers: [],
    sources: [sampleSource],
    record_version: 2,
    updated_at: '2026-10-20T10:00:00+08:00',
    review_status: 'reviewed',
    visibility: 'public',
    quality_flags: [],
  },
  {
    entity_type: 'achievement',
    achievement_id: '00000000-0000-4000-8000-000000000003',
    type: 'patent',
    title: '一种基于图结构的文献关联检索方法',
    year: 2024,
    authors: [],
    institutions: [],
    domains: [],
    identifiers: ['CN000000000A'],
    sources: [sampleSource],
    record_version: 1,
    updated_at: '2026-10-01T10:00:00+08:00',
    review_status: 'reviewed',
    visibility: 'public',
    quality_flags: [],
  },
]

function respond(status: number, body: Payload): Response {
  const headers = new Headers({
    'X-Request-Id': body.request_id,
    'X-Schema-Version': body.schema_version,
    'Cache-Control': 'no-store',
  })
  if (status === 401) headers.set('WWW-Authenticate', 'Session realm="ScholarFlow"')
  return Response.json(body, { status, headers })
}

/** 仅供开发和测试注入。每个实例独立保存资料，未模拟的请求不会转发到网络。 */
export function createMockFetch(scenario: MockScenario): typeof fetch {
  const token = crypto.randomUUID()
  const receipts = new Map<
    string,
    { edit: Schema['EditProfile']; account: Schema['AccountProfile'] }
  >()
  const account: Schema['Account'] = {
    account_id: '00000000-0000-4000-8000-000000000001',
    login_name: 'researcher01',
    roles: ['researcher'],
  }
  const profile: Schema['AccountProfile'] = {
    ...account,
    display_name: '模拟研究员',
    enabled: true,
    version: scenario === 'conflict' ? 2 : 1,
  }
  const expiresAt = new Date(Date.now() + 7 * 24 * 60 * 60 * 1000).toISOString()

  return async (input, init) => {
    const target = input instanceof Request ? input : new URL(input, 'https://mock.example.invalid')
    const request = new Request(target, init)
    await Promise.resolve()
    request.signal.throwIfAborted()
    const meta = {
      request_id: request.headers.get('X-Request-Id') ?? crypto.randomUUID(),
      schema_version: '1.0' as const,
    }
    const route = request.method + ' ' + new URL(request.url).pathname
    const url = new URL(request.url)
    if (route === 'GET /api/v1/sessions/csrf') {
      return respond(200, { ...meta, csrf_token: token })
    }
    if (scenario === 'expired') {
      return respond(401, { ...meta, code: 'UNAUTHENTICATED', message: '会话已过期，请重新登录' })
    }
    if (scenario === 'unavailable') {
      return respond(503, {
        ...meta,
        code: 'SERVICE_UNAVAILABLE',
        message: '服务暂不可用，请稍后重试',
      })
    }
    if (route === 'GET /api/v1/statistics' || route === 'GET /api/v1/statistics/institutions') {
      return respond(200, { ...meta, ...mockStatistics(url, works) })
    }
    if (route === 'GET /api/v1/statistics/collaborations') {
      return respond(200, { ...meta, ...mockNetwork(url, works) })
    }
    if (route === 'GET /api/v1/suggestions') {
      const needle = (url.searchParams.get('q') ?? '').toLocaleLowerCase('zh-CN')
      const entity = url.searchParams.get('entity_type') ?? 'achievement'
      const suggestions = [
        ...works.map((item) => ({
          entity_type: item.entity_type,
          id: item.achievement_id,
          label: item.title,
        })),
        ...scholars.map((item) => ({
          entity_type: item.entity_type,
          id: item.scholar_id,
          label: item.name,
        })),
        ...institutions.map((item) => ({
          entity_type: item.entity_type,
          id: item.institution_id,
          label: item.name,
        })),
      ].filter(
        (item) =>
          item.entity_type === entity && item.label.toLocaleLowerCase('zh-CN').includes(needle),
      )
      return respond(200, {
        ...meta,
        items: suggestions.slice(0, Number(url.searchParams.get('limit') ?? 10)),
      })
    }
    if (route === 'GET /api/v1/search') {
      const entity = (url.searchParams.get('entity_type') ??
        'achievement') as Schema['SearchPage']['entity_type']
      const page = Number(url.searchParams.get('page') ?? 1)
      const pageSize = Number(url.searchParams.get('page_size') ?? 20)
      if (
        !['achievement', 'scholar', 'institution'].includes(entity) ||
        !Number.isInteger(page) ||
        page < 1 ||
        !Number.isInteger(pageSize) ||
        pageSize < 1 ||
        pageSize > 100
      ) {
        return respond(400, { ...meta, code: 'INVALID_INPUT', message: '检索参数无效' })
      }
      if (page > 1 && url.searchParams.get('snapshot_token') !== snapshot) {
        return respond(409, { ...meta, code: 'CONFLICT', message: '检索快照已过期，请重新查询' })
      }
      const needle = (url.searchParams.get('q') ?? '').trim().toLocaleLowerCase('zh-CN')
      const all: (Schema['Work'] | Schema['Scholar'] | Schema['Institution'])[] =
        entity === 'achievement' ? works : entity === 'scholar' ? scholars : institutions
      let filtered = all.filter((item) => {
        const label = item.entity_type === 'achievement' ? item.title : item.name
        return !needle || label.toLocaleLowerCase('zh-CN').includes(needle)
      })
      if (entity === 'achievement') {
        const types = url.searchParams.getAll('type')
        const institutionIds = url.searchParams.getAll('institution_id')
        const domainIds = url.searchParams.getAll('domain_id')
        const authorIds = url.searchParams.getAll('author_id')
        const from = Number(url.searchParams.get('year_from') ?? 0)
        const to = Number(url.searchParams.get('year_to') ?? 9999)
        filtered = filtered.filter((item) => {
          if (item.entity_type !== 'achievement') return false
          return (
            (!types.length || types.includes(item.type)) &&
            (!authorIds.length ||
              item.authors.some(
                (author) => author.scholar_id && authorIds.includes(author.scholar_id),
              )) &&
            (!item.year || (item.year >= from && item.year <= to)) &&
            ((!url.searchParams.has('year_from') && !url.searchParams.has('year_to')) ||
              item.year !== null) &&
            (!institutionIds.length ||
              item.institutions.some((value) => institutionIds.includes(value.id))) &&
            (!domainIds.length || item.domains.some((value) => domainIds.includes(value.id)))
          )
        })
      }
      if (url.searchParams.get('sort') === 'year_desc' && entity === 'achievement') {
        filtered = [...filtered].sort((left, right) => {
          if (left.entity_type !== 'achievement' || right.entity_type !== 'achievement') return 0
          return (right.year ?? -1) - (left.year ?? -1)
        })
      }
      const visibleWorks = filtered.filter(
        (item): item is Schema['Work'] => item.entity_type === 'achievement',
      )
      const typeBuckets = workTypes
        .map((type) => ({
          key: type,
          label: { paper: '论文', project: '项目', patent: '专利', award: '奖励' }[type],
          count: visibleWorks.filter((item) => item.type === type).length,
        }))
        .filter((bucket) => bucket.count > 0)
      const body: Schema['SearchPage'] = {
        ...meta,
        items: filtered.slice((page - 1) * pageSize, page * pageSize),
        total: filtered.length,
        page,
        page_size: pageSize,
        has_next: page * pageSize < filtered.length,
        entity_type: entity,
        facets: {
          type: typeBuckets,
          year: [
            ...new Set(visibleWorks.flatMap((item) => (item.year === null ? [] : [item.year]))),
          ]
            .sort((left, right) => right - left)
            .map((year) => ({
              key: String(year),
              label: `${year} 年`,
              count: visibleWorks.filter((item) => item.year === year).length,
            })),
          institution_id: institutions.map((item) => ({
            key: item.institution_id,
            label: item.name,
            count: visibleWorks.filter((work) =>
              work.institutions.some((value) => value.id === item.institution_id),
            ).length,
          })),
          domain_id: [
            ...visibleWorks
              .reduce((buckets, item) => {
                for (const domain of item.domains) {
                  const bucket = buckets.get(domain.id)
                  if (bucket) bucket.count += 1
                  else buckets.set(domain.id, { key: domain.id, label: domain.name, count: 1 })
                }
                return buckets
              }, new Map<string, { key: string; label: string; count: number }>())
              .values(),
          ],
        },
        snapshot_token: snapshot,
        index_version: 'mock-1',
        visibility_changed: needle === '公开范围变化',
        updated_at: '2026-11-15T10:00:00+08:00',
      }
      return respond(200, body)
    }
    const achievement = route.match(/^GET \/api\/v1\/achievements\/([0-9a-f-]+)$/i)
    if (achievement) {
      const work = works.find((item) => item.achievement_id === achievement[1])
      if (!work) return respond(404, { ...meta, code: 'NOT_FOUND', message: '资料不存在或不可见' })
      const detail: Schema['WorkDetail'] = {
        ...meta,
        work,
        detail:
          work.type === 'paper'
            ? {
                type: 'paper',
                venue: '模拟期刊',
                ...(work.identifiers[0] ? { doi: work.identifiers[0] } : {}),
              }
            : work.type === 'patent'
              ? { type: 'patent', country_code: 'CN', documents: [] }
              : work.type === 'project'
                ? { type: 'project', funder: '模拟基金' }
                : { type: 'award', issuer: '模拟单位' },
        citation: `${work.title}. 模拟资料, ${work.year ?? 'n.d.'}.`,
      }
      return respond(200, detail)
    }
    const scholar = route.match(/^GET \/api\/v1\/scholars\/([0-9a-f-]+)$/i)
    if (scholar) {
      const found = scholars.find((item) => item.scholar_id === scholar[1])
      return found
        ? respond(200, { ...meta, scholar: found })
        : respond(404, { ...meta, code: 'NOT_FOUND', message: '资料不存在或不可见' })
    }
    const institution = route.match(/^GET \/api\/v1\/institutions\/([0-9a-f-]+)$/i)
    if (institution) {
      const found = institutions.find((item) => item.institution_id === institution[1])
      return found
        ? respond(200, { ...meta, institution: found })
        : respond(404, { ...meta, code: 'NOT_FOUND', message: '资料不存在或不可见' })
    }
    if (route === 'GET /api/v1/sessions/current') {
      return respond(200, { ...meta, account, expires_at: expiresAt })
    }
    if (route === 'GET /api/v1/accounts/me') {
      return respond(200, { ...meta, account: profile })
    }
    if (route !== 'PATCH /api/v1/accounts/me') {
      return respond(404, { ...meta, code: 'NOT_FOUND', message: '此接口尚未配置模拟响应' })
    }
    if (request.headers.get('X-CSRF-Token') !== token) {
      return respond(403, { ...meta, code: 'FORBIDDEN', message: '请重新获取防伪值' })
    }
    const edit: unknown = await request.json().catch(() => undefined)
    request.signal.throwIfAborted()
    const key = request.headers.get('Idempotency-Key')?.toLowerCase()
    if (!key || !uuid.test(key) || !isProfileEdit(edit)) {
      return respond(400, { ...meta, code: 'INVALID_INPUT', message: '请检查请求键和个人资料' })
    }
    // 写入成功后旧版本已过期。先按原键重放当时的资料，沿用本次传输的请求编号。
    const previous = receipts.get(key)
    if (previous) {
      const fields = ['expected_version', 'display_name', 'email', 'institution_name'] as const
      if (fields.some((field) => previous.edit[field] !== edit[field])) {
        return respond(409, { ...meta, code: 'CONFLICT', message: '修改内容后请使用新的请求键' })
      }
      return respond(200, { ...meta, account: previous.account })
    }
    if (edit.expected_version !== profile.version) {
      return respond(409, {
        ...meta,
        code: 'CONFLICT',
        message: '个人资料已更新，请重新读取后核对',
        current_version: profile.version,
      })
    }
    if (edit.display_name !== undefined) {
      profile.display_name = edit.display_name ?? profile.login_name
    }
    for (const field of ['email', 'institution_name'] as const) {
      const value = edit[field]
      if (value === null) delete profile[field]
      else if (value !== undefined) profile[field] = value
    }
    profile.version++
    receipts.set(key, { edit, account: structuredClone(profile) })
    return respond(200, { ...meta, account: profile })
  }
}
