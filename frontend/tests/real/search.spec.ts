import { execFileSync } from 'node:child_process'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { expect, test } from '@playwright/test'

const ids = {
  institution: '98000000-0000-4000-8000-000000000101',
  scholars: ['98000000-0000-4000-8000-000000000201', '98000000-0000-4000-8000-000000000202'],
  papers: ['98000000-0000-4000-8000-000000000301', '98000000-0000-4000-8000-000000000302'],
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
    sql(`SELECT id || ',' || record_version FROM scholar.achievement
    WHERE id IN ('${ids.papers[0]}','${ids.papers[1]}')`)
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
  sql(`BEGIN; SET LOCAL search_path=scholar,pg_catalog;
    SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
      set_config('sf.system_actor','issue98-fixture',true),
      set_config('sf.reason','reset isolated fixture',true);
    UPDATE achievement SET visibility='public',record_version=record_version+1
      WHERE id IN ('${ids.papers[0]}','${ids.papers[1]}') AND visibility<>'public';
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
  const result = await request.get(
    `${origin}/api/v1/search?entity_type=achievement&q=10.9800%2Fold&sort=year_desc`,
  )
  expect(result.ok()).toBeTruthy()
  const body = await result.json()
  expect(body.total).toBe(2)
  expect(body.items[0].achievement_id).toBe(ids.papers[0])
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
  await page.goto(`/?${query}&page=2&snapshot_token=${token}`)
  await expect(page.getByRole('heading', { name: /共找到/ })).toContainText('共找到 2 项成果')
  await expect(page.getByRole('link', { name: /星河检索旧论文/ })).toBeVisible()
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

test('撤回后旧快照按当前公开范围重算，详情与提示不可见', async ({ request }) => {
  const query = 'entity_type=achievement&q=星河检索&sort=year_desc&page_size=1'
  const first = await (await request.get(`${origin}/api/v1/search?${query}`)).json()
  const token = first.snapshot_token as string
  sql(`BEGIN; SET LOCAL search_path=scholar,pg_catalog;
    SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
      set_config('sf.system_actor','issue98-fixture',true),
      set_config('sf.reason','withdraw isolated fixture',true);
    UPDATE achievement SET visibility='private',record_version=record_version+1
      WHERE id='${ids.papers[1]}'; COMMIT;`)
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
  expect((await restored.json()).total).toBe(1)
})
