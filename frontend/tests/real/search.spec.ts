import { execFileSync } from 'node:child_process'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { expect, test } from '@playwright/test'

const ids = {
  institution: '98000000-0000-4000-8000-000000000101',
  scholars: ['98000000-0000-4000-8000-000000000201', '98000000-0000-4000-8000-000000000202'],
  papers: ['98000000-0000-4000-8000-000000000301', '98000000-0000-4000-8000-000000000302'],
  project: '98000000-0000-4000-8000-000000000303',
  sort: [1, 2, 3].map((n) => `98000000-0000-4000-8000-${String(500 + n).padStart(12, '0')}`),
  snapshot: [1, 2, 3, 4, 5].map(
    (n) => `98000000-0000-4000-8000-${String(400 + n).padStart(12, '0')}`,
  ),
}
const postgres = 'scholarflow-issue98-postgres-test-1'
const search = 'scholarflow-issue98-search-test-1'
const es = 'http://127.0.0.1:29200'
const origin = 'https://localhost:5173'

function sql(statement: string) {
  return execFileSync(
    'docker',
    [
      'exec',
      '-i',
      postgres,
      'psql',
      '-X',
      '-v',
      'ON_ERROR_STOP=1',
      '-U',
      'sf_bootstrap',
      '-d',
      'scholarflow_test',
      '-At',
      '-f',
      '-',
    ],
    { input: statement, encoding: 'utf8' },
  ).trim()
}

function setVisibility(achievementIds: string[], visibility: 'public' | 'private') {
  sql(`BEGIN; SET LOCAL search_path=scholar,pg_catalog;
    SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
      set_config('sf.system_actor','issue98-fixture',true),
      set_config('sf.reason','set isolated fixture visibility',true);
    UPDATE achievement SET visibility='${visibility}',record_version=record_version+1
      WHERE id IN (${achievementIds.map((id) => `'${id}'`).join(',')})
      AND visibility<>'${visibility}'; COMMIT;`)
}

function withdraw(achievementIds: string[]) {
  setVisibility(achievementIds, 'private')
}

async function index(kind: string, id: string, body: Record<string, unknown>) {
  const result = await fetch(`${es}/sf-${kind}/_doc/${id}?refresh=true`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  })
  expect(result.ok, `${kind} index write`).toBeTruthy()
}

async function seedIndex() {
  execFileSync(
    'python',
    [
      '-c',
      "from scripts.local_search import LocalSearch; LocalSearch('http://127.0.0.1:29200', test=True).prepare()",
    ],
    { cwd: fileURLToPath(new URL('../../..', import.meta.url)), encoding: 'utf8' },
  )
  const versions = new Map(
    sql(
      "SELECT id || ',' || record_version FROM scholar.achievement WHERE id::text LIKE '98000000-%'",
    )
      .split('\n')
      .map((row) => row.split(',') as [string, string]),
  )
  const base = {
    review_status: 'reviewed',
    visibility: 'public',
    record_version: 1,
    institution_ids: [ids.institution],
    domain_ids: [],
    quality_flags: [],
  }
  for (const [n, id] of ids.papers.entries()) {
    await index('achievement', id, {
      ...base,
      record_version: Number(versions.get(id)),
      achievement_id: id,
      type: 'paper',
      title: `星河检索${n ? '新论文 10.9800/old' : '旧论文'}`,
      title_normalized: `星河检索${n ? '新论文 10.9800/old' : '旧论文'}`,
      authors: ['李星河'],
      institutions: ['星河实验大学'],
      identifiers: [`10.9800/${n ? 'new' : 'old'}`],
      author_ids: [ids.scholars[n]],
      year: n ? 2025 : 2023,
    })
  }
  await index('achievement', ids.project, {
    ...base,
    record_version: Number(versions.get(ids.project)),
    achievement_id: ids.project,
    type: 'project',
    title: '联调项目样本',
    title_normalized: '联调项目样本',
    authors: [],
    institutions: ['星河实验大学'],
    identifiers: ['issue98-project'],
    author_ids: [],
    year: 2021,
  })
  for (const [n, id] of ids.sort.entries()) {
    const title = ['排序样本 A', '联调排序论文 B', '联调排序 C'][n]
    await index('achievement', id, {
      ...base,
      record_version: Number(versions.get(id)),
      achievement_id: id,
      type: n === 0 ? 'project' : 'paper',
      title,
      title_normalized: title,
      authors: n === 1 ? ['联调排序'] : [],
      institutions: [],
      institution_ids: [],
      identifiers: [n === 0 ? '联调排序' : `10.9800/sort-${n}`],
      author_ids: [],
      year: [2015, 2024, 2025][n],
    })
  }
  for (const [n, id] of ids.snapshot.entries()) {
    await index('achievement', id, {
      ...base,
      record_version: Number(versions.get(id)),
      achievement_id: id,
      type: 'paper',
      title: `联调快照 ${String.fromCharCode(65 + n)}`,
      title_normalized: `联调快照 ${String.fromCharCode(65 + n)}`,
      authors: [],
      institutions: [],
      institution_ids: [],
      identifiers: [`10.9800/snapshot-${String.fromCharCode(97 + n)}`],
      author_ids: [],
      year: 2024,
    })
  }
  for (const [n, id] of ids.scholars.entries()) {
    await index('scholar', id, {
      ...base,
      scholar_id: id,
      name: '李星河',
      achievement_ids: [ids.papers[n]],
      year: n ? 2025 : 2023,
      identifiers: [],
    })
  }
  await index('institution', ids.institution, {
    ...base,
    institution_id: ids.institution,
    name: '星河实验大学',
    achievement_ids: ids.papers,
    year: 2025,
    identifiers: [],
  })
}

async function seedSortFixture() {
  const existing = sql(`SELECT count(*) FROM scholar.achievement WHERE id='${ids.sort[0]}'`)
  if (existing === '0') {
    const file = fileURLToPath(new URL('./search-sort-fixture.sql', import.meta.url))
    sql(readFileSync(file, 'utf8'))
  }
}

test.beforeAll(async () => {
  for (const name of [postgres, search]) {
    const label = execFileSync(
      'docker',
      ['inspect', name, '--format', '{{index .Config.Labels "com.docker.compose.project"}}'],
      { encoding: 'utf8' },
    ).trim()
    expect(label).toBe('scholarflow-issue98')
  }
  expect(sql('SELECT current_database()')).toBe('scholarflow_test')
  expect(
    sql(
      "SELECT count(*) FROM pg_stat_activity WHERE datname='scholarflow_test' AND usename='sf_web_test' AND state IS NOT NULL",
    ),
  ).not.toBe('0')
  const info = (await (await fetch(es)).json()) as {
    cluster_name: string
    version: { number: string }
  }
  expect(info.cluster_name).toBe('scholarflow-test')
  expect(info.version.number).toBe('7.10.2')
  const health = await fetch('http://127.0.0.1:8080/actuator/health')
  expect(health.ok).toBeTruthy()

  if (
    sql("SELECT count(*) FROM scholar.data_source WHERE source_name='issue98-synthetic'") === '0'
  ) {
    const file = fileURLToPath(new URL('./search-fixture.sql', import.meta.url))
    sql(readFileSync(file, 'utf8'))
  }
  await seedSortFixture()
  sql(`BEGIN; SET LOCAL search_path=scholar,pg_catalog;
    SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
      set_config('sf.system_actor','issue98-fixture',true),
      set_config('sf.reason','reset isolated fixture',true);
    UPDATE achievement SET visibility='public',record_version=record_version+1
      WHERE id::text LIKE '98000000-%' AND visibility<>'public';
    UPDATE achievement SET title='星河检索新论文 10.9800/old',
      title_normalized='星河检索新论文 10.9800/old',record_version=record_version+1
      WHERE id='${ids.papers[1]}' AND title<>'星河检索新论文 10.9800/old'; COMMIT;`)
  await seedIndex()
  await expect
    .poll(
      async () => {
        try {
          return (await fetch('http://127.0.0.1:8080/api/v1/search?q=星河检索')).status
        } catch {
          return 0
        }
      },
      { timeout: 20_000 },
    )
    .toBe(200)
})

test('真实成果检索、筛选和详情', async ({ page, request }) => {
  const result = await request.get(`${origin}/api/v1/search?entity_type=achievement&q=星河检索`)
  expect(result.ok()).toBeTruthy()
  expect((await result.json()).total).toBe(2)
  expect(sql("SELECT count(*) FROM scholar.public_work WHERE title LIKE '星河检索%'")).toBe('2')
  const suggestion = await (
    await request.get(`${origin}/api/v1/suggestions?entity_type=achievement&q=星河检索旧`)
  ).json()
  expect(JSON.stringify(suggestion)).toContain(ids.papers[0])
  await page.goto('/?q=星河检索&entity_type=achievement')
  await expect(page.getByRole('heading', { name: /共找到/ })).toContainText('共找到 2 项成果')
  await expect(page.getByRole('link', { name: /星河检索旧论文/ })).toBeVisible()
  await page.getByRole('link', { name: /星河检索旧论文/ }).click()
  await expect(page.getByText('星河检索旧论文').first()).toBeVisible()
  await page
    .getByRole('navigation', { name: '面包屑' })
    .getByRole('link', { name: '成果检索' })
    .click()
  await expect(page).toHaveURL((url) => url.searchParams.get('q') === '星河检索')
  await page.goto('/?q=星河检索&entity_type=achievement&year_from=2025&year_to=2025')
  await expect(page.getByRole('heading', { name: /共找到/ })).toContainText('共找到 1 项成果')
})

test('旧论文 DOI 精确命中优先于新论文题名', async ({ request }) => {
  for (const sort of ['relevance', 'year_desc']) {
    const result = await request.get(
      `${origin}/api/v1/search?entity_type=achievement&q=10.9800%2Fold&sort=${sort}`,
    )
    expect(result.ok()).toBeTruthy()
    const body = await result.json()
    expect(body.total).toBe(2)
    expect(body.items[0].achievement_id).toBe(ids.papers[0])
  }
})

test('T-08 相关性与年份排序切换保持 A 首位并交换 B、C', async ({ page, request }) => {
  const query = 'entity_type=achievement&q=联调排序'
  const resultIds = () =>
    page
      .locator('section[aria-label="检索结果"] a[href*="/achievements/"]')
      .evaluateAll((links) =>
        links.map((link) => (link as HTMLAnchorElement).pathname.split('/').at(-1)),
      )
  const relevance = await (await request.get(`${origin}/api/v1/search?${query}`)).json()
  expect(relevance.items.map((item: { achievement_id: string }) => item.achievement_id)).toEqual(
    ids.sort,
  )
  const year = await (await request.get(`${origin}/api/v1/search?${query}&sort=year_desc`)).json()
  expect(year.items.map((item: { achievement_id: string }) => item.achievement_id)).toEqual([
    ids.sort[0],
    ids.sort[2],
    ids.sort[1],
  ])
  await page.goto(`/?${query}`)
  await expect(
    page.locator('section[aria-label="检索结果"] a[href*="/achievements/"]'),
  ).toHaveCount(3)
  await expect.poll(resultIds).toEqual(ids.sort)
  await page.getByLabel('排序').selectOption('year_desc')
  await expect(page).toHaveURL(/sort=year_desc/)
  await expect.poll(resultIds).toEqual([ids.sort[0], ids.sort[2], ids.sort[1]])
})

test('同名异人和机构资料按编号保留', async ({ page, request }) => {
  const scholars = await (
    await request.get(`${origin}/api/v1/search?entity_type=scholar&q=李星河`)
  ).json()
  expect(scholars.total).toBe(2)
  expect(new Set(scholars.items.map((item: { scholar_id: string }) => item.scholar_id)).size).toBe(
    2,
  )
  for (const id of ids.scholars) {
    expect((await request.get(`${origin}/api/v1/scholars/${id}`)).ok()).toBeTruthy()
  }
  await page.goto('/?entity_type=institution&q=星河实验大学')
  await expect(page.getByRole('heading', { name: /共找到/ })).toContainText('共找到 1 项机构')
  expect((await request.get(`${origin}/api/v1/institutions/${ids.institution}`)).ok()).toBeTruthy()
})

test('论文与项目组合筛选和分面与独立数据库一致', async ({ page, request }) => {
  const base = `entity_type=achievement&institution_id=${ids.institution}&year_from=2021&year_to=2025`
  const mixed = await (
    await request.get(`${origin}/api/v1/search?${base}&type=paper&type=project`)
  ).json()
  const expected =
    sql(`SELECT count(*) FROM scholar.public_work w JOIN scholar.achievement_institution ai
    ON ai.achievement_id=w.id WHERE ai.institution_id='${ids.institution}'
    AND w.year BETWEEN 2021 AND 2025 AND w.type IN ('paper','project')`)
  expect(mixed.total).toBe(Number(expected))
  expect(mixed.total).toBe(3)
  expect(
    new Set(mixed.items.map((item: { achievement_id: string }) => item.achievement_id)).size,
  ).toBe(3)
  expect(
    mixed.facets.type.map((bucket: { key: string; count: number }) => [bucket.key, bucket.count]),
  ).toEqual(
    expect.arrayContaining([
      ['paper', 2],
      ['project', 1],
    ]),
  )
  const onlyProject = await (
    await request.get(`${origin}/api/v1/search?${base}&type=project`)
  ).json()
  expect(onlyProject.items.map((item: { achievement_id: string }) => item.achievement_id)).toEqual([
    ids.project,
  ])
  expect((await request.get(`${origin}/api/v1/achievements/${ids.project}`)).ok()).toBeTruthy()
  const impossible = await (
    await request.get(
      `${origin}/api/v1/search?${base.replace('year_from=2021', 'year_from=2025')}&type=project`,
    )
  ).json()
  expect(impossible.total).toBe(0)
  await page.goto(`/?${base}&type=project`)
  await expect(page.getByRole('heading', { name: /共找到/ })).toContainText('共找到 1 项成果')
  await expect(page.getByRole('link', { name: '联调项目样本' })).toBeVisible()
  await page.goto(`/?${base.replace('year_from=2021', 'year_from=2025')}&type=project`)
  await expect(
    page.getByText('没有匹配项。当前条件已保留，可以放宽筛选或更换关键词后再检索。'),
  ).toBeVisible()
  await expect(page.getByRole('link', { name: '联调项目样本' })).toHaveCount(0)
})

test('按原快照逐页读取，条件变动和修改凭据返回 409', async ({ page, request }) => {
  const query = 'entity_type=achievement&q=星河检索&sort=year_desc&page_size=1'
  const first = await (await request.get(`${origin}/api/v1/search?${query}`)).json()
  expect(first.items.map((item: { achievement_id: string }) => item.achievement_id)).toEqual([
    ids.papers[1],
  ])
  expect(first.has_next).toBe(true)
  const token = first.snapshot_token as string
  const second = await (
    await request.get(`${origin}/api/v1/search?${query}&page=2&snapshot_token=${token}`)
  ).json()
  expect(second.items.map((item: { achievement_id: string }) => item.achievement_id)).toEqual([
    ids.papers[0],
  ])
  expect(second.has_next).toBe(false)
  expect(
    (
      await request.get(
        `${origin}/api/v1/search?${query}&page=2&year_from=2025&snapshot_token=${token}`,
      )
    ).status(),
  ).toBe(409)
  expect(
    (
      await request.get(
        `${origin}/api/v1/search?${query}&page=2&snapshot_token=00000000-0000-4000-8000-000000000000`,
      )
    ).status(),
  ).toBe(409)
  await page.goto(`/?${query}`)
  await expect(page.getByRole('link', { name: /星河检索新论文/ })).toBeVisible()
  await expect(page).toHaveURL(/snapshot_token=/)
  const browserToken = new URL(page.url()).searchParams.get('snapshot_token')
  expect(browserToken).toBeTruthy()
  await page.getByRole('button', { name: '下一页' }).click()
  await expect(page).toHaveURL(
    (url) =>
      url.searchParams.get('page') === '2' &&
      url.searchParams.get('snapshot_token') === browserToken,
  )
  await expect(page.getByRole('heading', { name: /共找到/ })).toContainText('共找到 2 项成果')
  await expect(page.getByRole('link', { name: /星河检索旧论文/ })).toBeVisible()
  await page.getByRole('link', { name: /星河检索旧论文/ }).click()
  await page
    .getByRole('navigation', { name: '面包屑' })
    .getByRole('link', { name: '成果检索' })
    .click()
  await expect(page).toHaveURL(
    (url) =>
      url.searchParams.get('page') === '2' &&
      url.searchParams.get('snapshot_token') === browserToken,
  )
  await page.getByLabel('排序').selectOption('relevance')
  await expect(page).toHaveURL(
    (url) => url.searchParams.get('page') === '1' && !url.searchParams.has('snapshot_token'),
  )
})

test('五分钟后旧凭据失效，页面提供重新检索', async ({ page, request }) => {
  const query = 'entity_type=achievement&q=星河检索&page_size=1'
  const first = await (await request.get(`${origin}/api/v1/search?${query}`)).json()
  const token = first.snapshot_token as string
  sql(
    `UPDATE scholar.search_snapshot SET created_at=now()-interval '6 minutes' WHERE id='${token}'`,
  )
  expect(
    (await request.get(`${origin}/api/v1/search?${query}&page=2&snapshot_token=${token}`)).status(),
  ).toBe(409)
  await page.goto(`/?${query}&page=2&snapshot_token=${token}`)
  await expect(page.getByRole('button', { name: '重新检索' })).toBeVisible()
  await page.getByRole('button', { name: '重新检索' }).click()
  await expect(page).toHaveURL(
    (url) => url.searchParams.get('page') === '1' && !url.searchParams.has('snapshot_token'),
  )
  await expect(page.getByRole('heading', { name: /共找到/ })).toContainText('共找到 2 项成果')
})

test('T-24 原位置空页仍可继续翻页，数量和分面按公开状态重算', async ({ request }) => {
  const query = 'entity_type=achievement&q=联调快照&page_size=2'
  try {
    const first = await (await request.get(`${origin}/api/v1/search?${query}`)).json()
    expect(first.items.map((item: { achievement_id: string }) => item.achievement_id)).toEqual(
      ids.snapshot.slice(0, 2),
    )
    expect(first.total).toBe(5)
    const token = first.snapshot_token as string
    withdraw([ids.snapshot[1]!, ids.snapshot[4]!])
    const after = await (
      await request.get(`${origin}/api/v1/search?${query}&snapshot_token=${token}`)
    ).json()
    expect(after.items.map((item: { achievement_id: string }) => item.achievement_id)).toEqual([
      ids.snapshot[0],
    ])
    expect(after.total).toBe(3)
    expect(after.facets.year).toEqual(
      expect.arrayContaining([expect.objectContaining({ key: '2024', count: 3 })]),
    )
    expect(after.has_next).toBe(true)
    const page2 = await (
      await request.get(`${origin}/api/v1/search?${query}&page=2&snapshot_token=${token}`)
    ).json()
    expect(page2.items.map((item: { achievement_id: string }) => item.achievement_id)).toEqual(
      ids.snapshot.slice(2, 4),
    )
    expect(page2.has_next).toBe(false)
    withdraw([ids.snapshot[0]!])
    const empty = await (
      await request.get(`${origin}/api/v1/search?${query}&snapshot_token=${token}`)
    ).json()
    expect(empty.items).toEqual([])
    expect(empty.total).toBe(2)
    expect(empty.has_next).toBe(true)
    expect((await request.get(`${origin}/api/v1/achievements/${ids.snapshot[0]}`)).status()).toBe(
      404,
    )
  } finally {
    setVisibility(ids.snapshot, 'public')
  }
})

test('撤回后旧快照按当前公开范围重算，详情与提示不可见', async ({ request }) => {
  try {
    const query = 'entity_type=achievement&q=星河检索&sort=year_desc&page_size=1'
    const first = await (await request.get(`${origin}/api/v1/search?${query}`)).json()
    const token = first.snapshot_token as string
    withdraw([ids.papers[1]!])
    const page2 = await (
      await request.get(`${origin}/api/v1/search?${query}&page=2&snapshot_token=${token}`)
    ).json()
    expect(page2.total).toBe(1)
    expect(page2.visibility_changed).toBe(true)
    expect(page2.has_next).toBe(false)
    expect((await request.get(`${origin}/api/v1/achievements/${ids.papers[1]}`)).status()).toBe(404)
    const suggest = await (
      await request.get(`${origin}/api/v1/suggestions?entity_type=achievement&q=星河检索新`)
    ).json()
    expect(JSON.stringify(suggest)).not.toContain(ids.papers[1])
  } finally {
    setVisibility([ids.papers[1]!], 'public')
  }
})

test('检索节点只返回部分分片时拒绝不完整候选', async ({ page, request }) => {
  const fault = 'sf-achievement-fault'
  const created = await fetch(`${es}/${fault}`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      mappings: {
        properties: {
          title: { type: 'long' },
          visibility: { type: 'keyword' },
          review_status: { type: 'keyword' },
        },
      },
    }),
  })
  expect(created.ok).toBeTruthy()
  try {
    const alias = await fetch(`${es}/_aliases`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ actions: [{ add: { index: fault, alias: 'sf-achievement' } }] }),
    })
    expect(alias.ok).toBeTruthy()
    const partial = await fetch(`${es}/sf-achievement/_search?allow_partial_search_results=true`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        query: {
          bool: {
            filter: [{ term: { visibility: 'public' } }, { term: { review_status: 'reviewed' } }],
            should: [
              {
                multi_match: {
                  query: '星河检索',
                  type: 'most_fields',
                  fields: ['title^3', 'authors^2'],
                },
              },
            ],
            minimum_should_match: 1,
          },
        },
      }),
    })
    expect(partial.ok).toBeTruthy()
    const shards = (await partial.json()) as { _shards: { failed: number; successful: number } }
    expect(shards._shards.failed).toBeGreaterThan(0)
    expect(shards._shards.successful).toBeGreaterThan(0)
    const failed = await request.get(`${origin}/api/v1/search?q=星河检索`)
    expect(failed.status()).toBe(503)
    expect(failed.headers()['x-request-id']).toBeTruthy()
    await page.goto('/?q=星河检索')
    await expect(page.getByRole('alert')).toContainText('请求编号')
  } finally {
    const removed = await fetch(`${es}/${fault}`, { method: 'DELETE' })
    expect(removed.ok).toBeTruthy()
  }
  expect((await request.get(`${origin}/api/v1/search?q=星河检索`)).ok()).toBeTruthy()
})

test('隔离检索节点中断时返回 503，恢复后可重新查询', async ({ page, request }) => {
  execFileSync('docker', ['stop', '-t', '3', search], { encoding: 'utf8' })
  try {
    const failed = await request.get(`${origin}/api/v1/search?q=星河检索`)
    expect(failed.status()).toBe(503)
    expect(failed.headers()['x-request-id']).toBeTruthy()
    await page.goto('/?q=星河检索')
    await expect(page.getByRole('alert')).toContainText('请求编号')
  } finally {
    execFileSync('docker', ['start', search], { encoding: 'utf8' })
  }
  await expect
    .poll(
      async () => {
        try {
          return (await fetch(`${es}/_cluster/health?wait_for_status=yellow&timeout=2s`)).ok
        } catch {
          return false
        }
      },
      { timeout: 90_000 },
    )
    .toBe(true)
  await seedIndex()
  await expect
    .poll(
      async () => {
        try {
          return (await fetch('http://127.0.0.1:8080/api/v1/search?q=星河检索')).status
        } catch {
          return 0
        }
      },
      { timeout: 20_000 },
    )
    .toBe(200)
  const restored = await request.get(`${origin}/api/v1/search?q=星河检索`)
  expect(restored.ok()).toBeTruthy()
  expect((await restored.json()).total).toBe(2)
})

test('数据库不能核实公开范围时不返回旧结果或计数', async ({ request }) => {
  test.setTimeout(90_000)
  sql(`ALTER ROLE sf_web_test NOLOGIN;
    SELECT pg_terminate_backend(pid) FROM pg_stat_activity
    WHERE datname='scholarflow_test' AND usename='sf_web_test' AND pid<>pg_backend_pid();`)
  try {
    const failed = await request.get(`${origin}/api/v1/search?q=星河检索`, { timeout: 45_000 })
    expect(failed.status()).toBe(503)
    expect(failed.headers()['x-request-id']).toBeTruthy()
    const body = (await failed.json()) as Record<string, unknown>
    expect(body).not.toHaveProperty('items')
    expect(body).not.toHaveProperty('total')
    expect(body).not.toHaveProperty('facets')
  } finally {
    sql('ALTER ROLE sf_web_test LOGIN;')
  }
  await expect
    .poll(
      async () => {
        try {
          return (await fetch('http://127.0.0.1:8080/api/v1/search?q=星河检索')).status
        } catch {
          return 0
        }
      },
      { timeout: 30_000 },
    )
    .toBe(200)
})
