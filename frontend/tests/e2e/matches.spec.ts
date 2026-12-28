import { expect, test } from '@playwright/test'
import type { components } from '../../src/api/generated/schema'

type Schema = components['schemas']

test('核对原件差异，取消不提交，跨来源采用题名时按登记来源提交', async ({ page, baseURL }) => {
  await page.setViewportSize({ width: 1080, height: 800 })
  const uuid = () => crypto.randomUUID()
  const account = {
    account_id: uuid(),
    login_name: 'review88',
    roles: ['reviewer'],
  } satisfies Schema['Account']
  const expires_at = new Date(Date.now() + 7200000).toISOString()
  const csrf = uuid()
  const candidate: Schema['Candidate'] = {
    candidate_id: uuid(),
    entity_type: 'achievement',
    left_id: uuid(),
    right_id: uuid(),
    score: 0.94,
    evidence_level: 'high',
    algorithm_version: 'match-v1',
    decision: 'pending',
  }
  const original = {
    kind: 'achievement',
    label: '图谱中的学术合作关系',
    version: 3,
    year: 2025,
    authors: ['林晓宁', '周明'],
    identifiers: [{ type: 'DOI', value: '10.1000/abc' }],
    institutions: ['第一大学'],
    affiliations: [],
    venue: '信息研究',
  } satisfies Omit<Schema['MatchOriginal'], 'object_id'>
  const left = {
    ...original,
    object_id: candidate.left_id,
    record_id: uuid(),
    source_name: '馆藏目录',
  }
  const right = {
    ...original,
    year: 2024,
    object_id: candidate.right_id,
    record_id: uuid(),
    source_name: '出版社目录',
    label: '知识图谱中的学术合作关系',
    version: 2,
  }
  const firstSource = uuid()
  const secondSource = uuid()
  const sourceIds = new Map<string, string>([
    [left.record_id, firstSource],
    [right.record_id, secondSource],
  ])
  const base = '/api/v1/match-candidates'
  const detail = base + '/' + candidate.candidate_id
  const writes: Schema['MatchDecision'][] = []
  const mergeId = uuid()
  await page.route('**/api/v1/**', async (route) => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    const id = request.headers()['x-request-id'] ?? ''
    const reply = (data: object) =>
      route.fulfill({
        headers: { 'X-Request-Id': id, 'X-Schema-Version': '1.0', 'Cache-Control': 'no-store' },
        json: { request_id: id, schema_version: '1.0', ...data },
      })
    if (path.endsWith('/sessions/current')) return reply({ account, expires_at })
    if (path.endsWith('/sessions/csrf')) return reply({ csrf_token: csrf })
    if (path === base)
      return reply({ items: [candidate], page: 1, page_size: 20, total: 1, has_next: false })
    if (path === detail)
      return reply({
        candidate,
        left_label: left.label,
        right_label: right.label,
        left_original: left,
        right_original: right,
        left_version: left.version,
        right_version: right.version,
        conflicts: [],
        missing_left: ['source_consistency'],
        missing_right: [],
        evidence_summary: '两份记录的 DOI 一致，请核对题名和年份差异。',
        feature_scores: [
          { feature: 'title', score: 0.91 },
          { feature: 'authors', score: 1 },
          { feature: 'year', score: 0.5 },
        ],
      })
    if (path === '/api/v1/achievement-reviews') {
      const id = new URL(request.url()).searchParams.get('q')
      const item = id === left.object_id ? left : right
      const row: Schema['ReviewItem'] = {
        achievement_id: item.object_id,
        title: item.label,
        type: 'paper',
        record_version: item.version,
        review_status: 'pending',
        visibility: 'private',
        quality_flags: [],
        source_ids: item === left ? [firstSource] : [firstSource, secondSource],
      }
      return reply({ items: [row], total: 1, page: 1, page_size: 20, has_next: false })
    }
    if (path.startsWith('/api/v1/source-records/')) {
      const record_id = path.split('/').pop() ?? ''
      const at = '2026-06-01T12:00:00Z'
      return reply({
        record_id,
        source_id: sourceIds.get(record_id),
        source_url: 'https://example.org/catalog',
        collected_at: at,
        last_seen_at: at,
        license_note: '公开元数据',
        batch_ids: [],
        digest: '0'.repeat(64),
      })
    }
    if (path !== detail + '/decisions') return route.abort()
    expect(request.method()).toBe('POST')
    expect(request.headers()['x-csrf-token'] === csrf).toBe(true)
    expect(request.headers()['idempotency-key']).toBeTruthy()
    writes.push(request.postDataJSON())
    return reply({
      candidate: { ...candidate, decision: 'accepted' },
      merge_id: mergeId,
      record_version: 4,
    })
  })

  await page.goto(new URL('/admin', baseURL ?? 'http://127.0.0.1:5173').href)
  await page.getByRole('link', { name: '候选核实与合并' }).click()
  await page.getByRole('button', { name: '查看详情' }).click()
  const table = page.getByRole('table', { name: '两端原件比对' })
  await expect(table.getByText('来源一致性')).toBeVisible()
  await expect(table.getByText(right.label, { exact: true })).toBeVisible()
  const reason = 'DOI 与作者一致，采用出版目录的题名和年份'
  await page.getByLabel('核实理由').fill(reason)
  const submit = page.getByRole('button', { name: '合并对象' })
  await page.getByRole('radio', { name: /保留右侧/ }).check()
  await page.getByRole('checkbox', { name: /题名改用左侧/ }).check()
  await expect(page.getByText(/两端已关联同一来源/)).toBeVisible()
  await expect(submit).toBeDisabled()
  await page.getByRole('radio', { name: /保留左侧/ }).check()
  await page.getByRole('checkbox', { name: /题名改用右侧/ }).check()
  await page.getByRole('checkbox', { name: /年份改用右侧/ }).check()
  await submit.click()
  await page.keyboard.press('Escape')
  await expect(submit).toBeFocused()
  expect(writes).toHaveLength(0)
  await submit.click()
  await page.getByRole('button', { name: '确认合并' }).click()
  await expect(page.getByText(new RegExp(mergeId))).toBeVisible()
  expect(writes).toEqual([
    {
      decision: 'accepted',
      left_version: 3,
      right_version: 2,
      algorithm_version: 'match-v1',
      reason,
      master_id: left.object_id,
      choices: [
        { property: 'title', source_id: secondSource },
        { property: 'year', source_id: secondSource },
      ],
    },
  ])
})
