import { expect, test, type Page } from '@playwright/test'
import type { components } from '../../src/api/generated/schema'
import { facts, id, prepare, setPaperVisible, type Facts, type Scope } from './statistics-db'

type Schema = components['schemas']
const institutions = [id(101), id(102)] as const
const graph = (page: Page) => page.getByRole('region', { name: '论文合作关系' })

test.beforeAll(async ({ request }) => prepare(request))

// 只读取本轮页面实际使用的响应。下拉框还会请求不带筛选的机构和领域分组。
async function response<T>(page: Page, path: string, metric?: string): Promise<T> {
  // 开发模式会取消首轮加载。只核对完整返回的请求，避免误读已中断的响应。
  const request = await page.waitForEvent('requestfinished', (req) => {
    const url = new URL(req.url())
    return (
      url.pathname === '/api/v1/statistics' + path &&
      (!metric ||
        (url.searchParams.get('dimensions') === 'year' &&
          url.searchParams.get('metric') === metric))
    )
  })
  const result = await request.response()
  if (!result) throw new Error('没有收到统计响应 ' + request.url())
  expect(result.status(), result.url()).toBe(200)
  return result.json()
}

async function update(page: Page, scope: Scope) {
  const form = page.getByRole('form', { name: '统计筛选' })
  const year = scope.year?.toString() ?? ''
  await form.getByLabel('起始年份').fill(year)
  await form.getByLabel('结束年份').fill(year)
  await form.getByRole('combobox', { name: '机构' }).selectOption(scope.institution ?? '')
  await form.getByRole('combobox', { name: '主领域' }).selectOption(scope.domain ?? '')
  for (const [value, label] of Object.entries({ paper: '论文', project: '项目', award: '奖励' })) {
    await form.getByRole('checkbox', { name: label }).setChecked(scope.type === value)
  }
  await form.getByRole('button', { name: '更新统计' }).click()
}

async function checkReport(page: Page, scope: Scope, action = () => update(page, scope)) {
  const db = facts(scope)
  const [works, people, ranking, network] = await Promise.all([
    response<Schema['Statistics']>(page, '', 'achievement_count'),
    response<Schema['Statistics']>(page, '', 'scholar_count'),
    response<Schema['Ranking']>(page, '/institutions'),
    response<Schema['Network']>(page, '/collaborations'),
    action(),
  ])
  const common = {
    ...(scope.year && { year_from: scope.year, year_to: scope.year }),
    ...(scope.institution && { institution_id: [scope.institution] }),
    ...(scope.domain && { domain_id: [scope.domain] }),
  }
  const filters = { ...common, ...(scope.type && { type: [scope.type] }) }
  for (const result of [works, people, ranking, network]) {
    expect(result.data_version).toBe(db.version)
  }
  expect(ranking.filters).toEqual(filters)
  expect(ranking.sample_count).toBe(db.works)
  expect(ranking.items).toEqual(db.ranks)
  expect(network.filters).toEqual(common)
  await checkNetwork(page, db, network)
  await checkSummary(page, db)
  await checkYears(page, db, filters, works, people)
  return db
}

async function checkNetwork(page: Page, db: Facts, network: Schema['Network']) {
  expect(network.sample_count).toBe(db.papers)
  expect(network.edges).toEqual(db.edges)
  expect(network.nodes.map((n) => n.id).sort()).toEqual(db.edges.length ? [id(201), id(202)] : [])
  expect(network.truncated).toBe(false)
  await expect(graph(page)).toContainText('参与计算的公开论文 ' + db.papers + ' 篇')
  const detail = graph(page).getByRole('table', { name: '合作关系明细' })
  const [pair] = db.edges
  if (pair) {
    await expect(graph(page).locator('svg')).toBeVisible()
    await expect(detail.locator('tbody td')).toHaveText(['林苗', '王宁', pair.weight + ' 篇'])
  } else {
    await expect(detail).toHaveCount(0)
    await expect(graph(page)).toContainText('当前范围没有符合条件的合作关系')
  }
}

async function checkSummary(page: Page, db: Facts) {
  for (const [label, count] of [
    ['公开成果', db.works],
    ['已确认学者', db.scholars],
    ['涉及机构', db.ranks.length],
  ] as const) {
    await expect(page.getByText(label, { exact: true }).locator('..').locator('strong')).toHaveText(
      String(count),
    )
  }
  await expect(page.getByText(/公开版本/)).toContainText('公开版本 ' + db.version)
  if (db.works) {
    await expect(page.getByText(/样本不足 5 项/)).toBeVisible()
    await page.getByText('查看机构明细').click()
    const rows = page.getByRole('table', { name: '机构明细' }).locator('tbody td')
    await expect(rows).toHaveText(
      db.ranks.flatMap((r) => [String(r.place), r.name, String(r.count), '样本不足']),
    )
    await page.getByText('查看年度明细').click()
  } else {
    await expect(page.getByText(/没有符合条件的公开成果/)).toBeVisible()
    await expect(page.getByText('查看年度明细')).toHaveCount(0)
    await expect(page.getByText('查看机构明细')).toHaveCount(0)
  }
}

async function checkYears(
  page: Page,
  db: Facts,
  filters: Schema['Ranking']['filters'],
  works: Schema['Statistics'],
  people: Schema['Statistics'],
) {
  // 夹具仅给 2021、2022 和 2024 登记覆盖依据。无样本时不补零。
  const years = !db.works ? [] : filters.year_from ? [filters.year_from] : [2021, 2022, 2023, 2024]
  for (const [result, metric, column, total] of [
    [works, 'achievement_count', 1, db.works],
    [people, 'scholar_count', 2, db.scholars],
  ] as const) {
    expect(result.query).toEqual({
      ...filters,
      metric,
      dimensions: ['year'],
      domain_mode: 'primary',
    })
    expect(result.sample_count).toBe(db.works)
    expect(result.total).toBe(total)
    const expected = years.map((year) => {
      const count = year === 2023 ? null : (db.years.find((row) => row[0] === year)?.[column] ?? 0)
      return {
        year: String(year),
        count,
        coverage: count === null ? 'unknown' : 'known',
        low: count !== null,
      }
    })
    expect(
      result.groups.map((g) => ({
        year: g.values[0]?.key,
        count: g.count,
        coverage: g.coverage,
        low: g.low_sample,
      })),
    ).toEqual(expected)
    if (!db.works) continue
    if (column === 2) await page.getByRole('button', { name: '学者人数' }).click()
    const annual = page.getByRole('table', { name: '年度明细' })
    await expect(
      annual.getByRole('columnheader', { name: column === 1 ? '成果数' : '学者人数' }),
    ).toBeVisible()
    await expect(annual.locator('tbody td')).toHaveText(
      expected.flatMap((r) => [
        r.year + ' 年',
        String(r.count ?? '—'),
        r.count === null ? '覆盖未知' : '样本不足',
      ]),
    )
  }
}

const open = (page: Page) =>
  checkReport(page, {}, async () => {
    await page.goto('/statistics')
  })

test('E2E-08 双来源合著论文只计一次，已覆盖空年与覆盖未知分开显示', async ({ page }) => {
  const all = await open(page)
  expect(all.years).toEqual([
    [2021, 1, 2],
    [2024, 2, 3],
  ])
  expect(all.ranks.map((r) => [r.name, r.place, r.count])).toEqual([
    ['云川大学', 1, 2],
    ['海城大学', 1, 2],
  ])
  expect(all.edges).toEqual([{ first_id: id(201), second_id: id(202), weight: 2 }])
  await checkReport(page, { domain: id(501) })
  const first = await checkReport(page, { year: 2021 })
  expect(first).toMatchObject({ works: 1, scholars: 2, papers: 1, edges: [{ weight: 1 }] })
  expect(first.ranks.map((r) => [r.place, r.count])).toEqual([
    [1, 1],
    [1, 1],
  ])
})

test('E2E-08 切换机构、成果类型和空范围后重查，缓存不能串用', async ({ page }) => {
  const all = await open(page)
  const first = { year: 2024, institution: institutions[0] }
  const second = { year: 2024, institution: institutions[1] }
  const a = await checkReport(page, first)
  expect(a).toMatchObject({ works: 1, scholars: 2, papers: 1 })
  expect(await checkReport(page, second)).toMatchObject({ works: 1, scholars: 1, papers: 0 })
  expect(await checkReport(page, first)).toEqual(a)
  await checkReport(page, { year: 2024, type: 'paper' })
  expect(await checkReport(page, { year: 2024, type: 'project' })).toMatchObject({
    works: 1,
    scholars: 1,
    papers: 1,
  })
  await expect(graph(page)).toContainText('合作关系始终只统计论文')
  expect(await checkReport(page, { year: 2024, type: 'award' })).toMatchObject({
    works: 0,
    years: [],
    papers: 1,
  })
  expect(
    await checkReport(page, {}, () =>
      page.getByRole('button', { name: '重置', exact: true }).click(),
    ),
  ).toEqual(all)
})

test('E2E-08 调高最低合作次数时标记截断，调回后恢复连线', async ({ page }) => {
  const all = await open(page)
  const region = graph(page)
  for (const min of [3, 1]) {
    const [network] = await Promise.all([
      response<Schema['Network']>(page, '/collaborations'),
      region.getByLabel('最低合作次数').fill(String(min)),
    ])
    expect(network).toMatchObject({
      min_weight: min,
      sample_count: 2,
      truncated: min === 3,
      edges: min === 3 ? [] : all.edges,
    })
    await expect(region.getByText(/部分关系因筛选/)).toHaveCount(min === 3 ? 1 : 0)
    await expect(region.locator('svg')).toHaveCount(min === 3 ? 0 : 1)
    if (min === 3) {
      expect(network.nodes).toEqual([])
      await expect(region).toContainText('当前范围没有符合条件的合作关系')
    } else await expect(region.getByRole('table')).toContainText('2 篇')
  }
})

test('E2E-08 公开版本变化后同一查询立即排除撤回论文', async ({ page, request }) => {
  const before = await open(page)
  let withdrawnVersion: number
  setPaperVisible(false)
  try {
    const after = await open(page)
    withdrawnVersion = after.version
    expect(after.version).toBeGreaterThan(before.version)
    expect(after).toMatchObject({ works: 2, papers: 1, edges: [{ weight: 1 }] })
    // 新版本刚完成计算。紧接着重查两次，确认复用该版本的结果。
    const query = '/api/v1/statistics?dimensions=year&metric=achievement_count'
    const first: Schema['Statistics'] = await (await request.get(query)).json()
    const repeat: Schema['Statistics'] = await (await request.get(query)).json()
    expect(first).toMatchObject({ data_version: after.version, total: 2 })
    expect(repeat.request_id).not.toBe(first.request_id)
    expect(repeat).toMatchObject({
      data_version: after.version,
      total: 2,
      calculated_at: first.calculated_at,
    })
  } finally {
    setPaperVisible(true)
  }
  const restored = await open(page)
  expect(restored.version).toBeGreaterThan(withdrawnVersion)
  expect(restored).toEqual({ ...before, version: restored.version })
})
