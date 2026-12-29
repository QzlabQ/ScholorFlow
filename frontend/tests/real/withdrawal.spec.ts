import { randomUUID } from 'node:crypto'
import { spawnSync } from 'node:child_process'
import {
  expect,
  test,
  type Browser,
  type BrowserContext,
  type APIRequestContext,
  type Page,
} from '@playwright/test'

import { publicMarker } from './public-marker'

const origin = process.env.SF_REAL_BASE_URL ?? 'https://localhost:5173'
const container = 'scholarflow-issue104-postgres-test-1'
const password = process.env.SF_REAL_DB_PASSWORD ?? ''
test.setTimeout(120_000)
test.use({ screenshot: 'off', trace: 'off', video: 'off' })

function docker(args: string[], input?: string) {
  const result = spawnSync('docker', args, {
    encoding: 'utf8',
    input,
    env: { ...process.env, PGPASSWORD: password },
  })
  if (result.status !== 0) throw new Error('隔离环境操作失败，请检查 Docker 服务和测试库配置')
  return result.stdout.trim()
}

function sql(statement: string) {
  return docker(
    [
      'exec',
      '-i',
      '-e',
      'PGPASSWORD',
      container,
      'psql',
      '-XqAt',
      '-v',
      'ON_ERROR_STOP=1',
      '-U',
      'sf_migration_test',
      '-d',
      'scholarflow_test',
      '-f',
      '-',
    ],
    statement,
  )
}

async function csrf(context: BrowserContext) {
  const response = await context.request.get(`${origin}/api/v1/sessions/csrf`)
  expect(response.status()).toBe(200)
  return ((await response.json()) as { csrf_token: string }).csrf_token
}

async function write(context: BrowserContext, path: string, data: object) {
  return context.request.post(`${origin}/api/v1${path}`, {
    data,
    headers: {
      Origin: origin,
      'X-CSRF-Token': await csrf(context),
      'Idempotency-Key': randomUUID(),
      'X-Schema-Version': '1.0',
    },
  })
}

async function administrator(browser: Browser) {
  const context = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  const login = `issue104_${randomUUID().slice(0, 8)}`
  const secret = randomUUID()
  const registration = await write(context, '/registrations', {
    login_name: login,
    password: secret,
  })
  expect(registration.status()).toBe(201)
  const id = ((await registration.json()) as { account: { account_id: string } }).account.account_id
  expect(id).toMatch(/^[0-9a-f-]{36}$/)
  sql(`UPDATE scholar.user_account SET roles=ARRAY['admin','researcher'] WHERE id='${id}';`)
  await context.close()
  const staff = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  const session = await write(staff, '/sessions', {
    login_name: login,
    password: secret,
    remember_me: false,
  })
  expect(session.status()).toBe(201)
  return staff
}

const es = 'http://127.0.0.1:29200'
const alias = es + '/sf-achievement'
// 来源配置只允许追加，临时机构和论文共用同一个测试来源。
const sourceName = 'Issue104撤回联调'

async function checkIsolation(request: APIRequestContext) {
  if (!password) throw new Error('需要 SF_REAL_DB_PASSWORD')
  for (const name of [container, 'scholarflow-issue104-search-test-1']) {
    expect(
      docker(['inspect', '-f', '{{index .Config.Labels "com.docker.compose.project"}}', name]),
    ).toBe('scholarflow-issue104')
  }
  expect(docker(['port', 'scholarflow-issue104-search-test-1', '9200/tcp'])).toBe('127.0.0.1:29200')
  expect((await (await fetch(es)).json()).cluster_name).toBe('scholarflow-test')
  expect(sql('SELECT current_database()')).toBe('scholarflow_test')
  expect(sql('SELECT count(*) FROM scholar.public_work')).toBe('0')

  // 网站可能使用不同的连接配置。先从公开接口读回一次性机构，再允许写入业务样本。
  const id = randomUUID()
  const name = '联调哨兵' + publicMarker()
  sql(`BEGIN;
    INSERT INTO scholar.data_source(source_name,endpoint,license_note,verified_at,enabled)
    VALUES ('${sourceName}','https://example.org/works','synthetic',now(),true)
    ON CONFLICT (source_name) DO NOTHING;
    INSERT INTO scholar.source_record(id,source_id,source_record_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
    SELECT '${id}',id,'${id}','https://example.org/check',now(),now(),'synthetic','issue104/${id}',repeat('b',64)
    FROM scholar.data_source WHERE source_name='${sourceName}';
    INSERT INTO scholar.institution(id,name,is_public) VALUES ('${id}','${name}',true);
    INSERT INTO scholar.profile_source(institution_id,record_id,display_allowed) VALUES ('${id}','${id}',true);
    COMMIT;`)
  try {
    const response = await request.get('/api/v1/institutions/' + id, { maxRedirects: 0 })
    const message = '网站后端必须连接 Issue #104 隔离数据库'
    expect(response.status(), message).toBe(200)
    const institution = (await response.json()).institution
    expect(institution?.institution_id === id && institution.name === name, message).toBe(true)
  } finally {
    sql(`BEGIN;
      DELETE FROM scholar.profile_source WHERE institution_id='${id}' AND record_id='${id}';
      DELETE FROM scholar.institution WHERE id='${id}';
      DELETE FROM scholar.source_record WHERE id='${id}';
      COMMIT;`)
  }
}

function seed() {
  const work = randomUUID(),
    record = randomUUID(),
    org = randomUUID()
  const portals = [randomUUID(), randomUUID()]
  const title = '合著撤回样本' + publicMarker()
  sql(`BEGIN;
 SET LOCAL search_path=scholar,pg_catalog;
 SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
 set_config('sf.system_actor','issue104-fixture',true),set_config('sf.reason','synthetic',true);
 INSERT INTO source_record(id,source_id,source_record_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
 SELECT '${record}',id,'${work}','https://example.org/works/shared',now(),now(),'synthetic','issue104/${work}',repeat('a',64) FROM data_source WHERE source_name='${sourceName}';
 INSERT INTO institution(id,name,is_public) VALUES ('${org}','联调大学',true);
 INSERT INTO achievement(id,type,title,title_normalized,primary_source_id,year,review_status,visibility)
 VALUES ('${work}','paper','${title}','${title}','${record}',2024,'reviewed','public');
 INSERT INTO paper(achievement_id,doi) VALUES ('${work}','10.1000/${work}');
 INSERT INTO achievement_source(achievement_id,record_id) VALUES ('${work}','${record}');
 INSERT INTO achievement_institution(achievement_id,institution_id) VALUES ('${work}','${org}');
 ${portals
   .map((portal, i) => {
     const person = randomUUID()
     return `INSERT INTO scholar(id,name,is_public) VALUES ('${person}','作者${i + 1}',true);
 INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES ('${person}','${record}',true);
 INSERT INTO scholar_portal(id,scholar_id) VALUES ('${portal}','${person}');
 INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed)
 VALUES ('${work}','作者${i + 1}',${i + 1},'${person}',true);
 INSERT INTO portal_item(portal_id,achievement_id,visibility) VALUES ('${portal}','${work}','public');`
   })
   .join('\n')}
 COMMIT;`)
  return { work, title, org, portals }
}

async function read(request: APIRequestContext, path: string) {
  const response = await request.get('/api/v1' + path)
  expect(response.status(), path).toBe(200)
  return response.json()
}

async function checkPublic(page: Page, sample: ReturnType<typeof seed>, snapshot?: string) {
  const { work, title, org, portals } = sample
  const count = snapshot ? 0 : 1
  const get = (path: string) => read(page.request, path)
  const query = '?entity_type=achievement&q=' + encodeURIComponent(title)
  const result = await get('/search' + query)
  expect(result.total).toBe(count)
  expect(result.items).toHaveLength(count)
  if (snapshot) {
    const old = await get('/search' + query + '&snapshot_token=' + snapshot)
    expect(old).toMatchObject({ total: 0, items: [], visibility_changed: true, has_next: false })
  } else expect(result.items[0].achievement_id).toBe(work)
  const suggestions = await get(
    '/suggestions?entity_type=achievement&q=' + encodeURIComponent('合著撤回'),
  )
  expect(JSON.stringify(suggestions).includes(work)).toBe(!snapshot)
  expect((await page.request.get('/api/v1/achievements/' + work)).status()).toBe(
    snapshot ? 404 : 200,
  )
  await page.goto('/' + query)
  await expect(
    page.getByRole('heading', { name: new RegExp('共找到 ' + count + ' 项成果') }),
  ).toBeVisible()
  await page.goto('/achievements/' + work)
  if (snapshot) await expect(page.getByText(/该资料不存在、已隐藏或已撤回/)).toBeVisible()
  await expect(page.getByRole('heading', { name: title, exact: true })).toHaveCount(count)
  for (const id of portals) {
    await page.goto('/scholars/' + id)
    await expect(page.getByText(new RegExp('公开成果 ' + count + ' 项'))).toBeVisible()
    if (snapshot) await expect(page.getByText('暂无公开成果')).toBeVisible()
    await expect(page.getByRole('heading', { name: title })).toHaveCount(count)
  }
  const ranks = await get('/statistics/institutions?limit=10')
  const graph = await get('/statistics/collaborations?min_weight=1&node_limit=50')
  const total = await get('/statistics?dimensions=year&metric=achievement_count')
  expect(total.total).toBe(count)
  expect(ranks.data_version).toBe(total.data_version)
  expect(graph.data_version).toBe(total.data_version)
  expect(ranks.items).toHaveLength(count)
  expect(graph.edges).toHaveLength(count)
  expect(graph.nodes).toHaveLength(count * 2)
  if (!snapshot) {
    expect(ranks.items[0]).toMatchObject({ institution_id: org, count: 1, place: 1 })
    expect(graph.edges[0].weight).toBe(1)
  }
  await page.goto('/statistics')
  await expect(page.getByText(/公开版本/)).toContainText('公开版本 ' + total.data_version)
  await expect(
    page.getByText('公开成果', { exact: true }).locator('..').locator('strong'),
  ).toHaveText(String(count))
  if (snapshot) {
    await expect(page.getByText(/没有符合条件的公开成果/)).toBeVisible()
    await expect(page.getByText('查看机构明细')).toHaveCount(0)
  } else {
    await page.getByText('查看机构明细').click()
    await expect(page.getByRole('table', { name: '机构明细' })).toContainText('联调大学')
  }
  await expect(page.getByRole('region', { name: '论文合作关系' }).locator('svg')).toHaveCount(count)
  return { token: result.snapshot_token as string, version: total.data_version as number }
}

async function block(value: boolean) {
  const res = await fetch(alias + '/_settings', {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ 'index.blocks.write': value }),
  })
  expect(res.ok).toBeTruthy()
}

test('E2E-10 索引保留旧文档时撤回合著论文，恢复后复查所有公开入口', async ({ browser, page }) => {
  await checkIsolation(page.request)
  const sample = seed()
  const { work, title } = sample
  const detail = await read(page.request, '/achievements/' + work)
  expect(detail.work.title).toBe(title)
  const indexed = async () => {
    const response = await fetch(alias + '/_doc/' + work)
    expect([200, 404]).toContain(response.status)
    return (await response.json()).found
  }
  await expect.poll(indexed, { timeout: 20000 }).toBe(true)
  await expect
    .poll(
      async () =>
        (await read(page.request, '/search?entity_type=achievement&q=' + encodeURIComponent(title)))
          .total,
    )
    .toBe(1)
  const before = await checkPublic(page, sample)
  expect(before.token).toBeTruthy()
  const staff = await administrator(browser)
  const task = `SELECT i.state FROM scholar.index_task i JOIN scholar.update_record u ON u.id=i.update_id WHERE u.entity_id='${work}' AND i.action='remove' ORDER BY u.to_version DESC LIMIT 1`
  try {
    const admin = await staff.newPage()
    await admin.goto('/admin/review')
    await admin.getByLabel('题名或成果编号').fill(work)
    await admin.getByRole('button', { name: '应用筛选' }).click()
    await admin.getByRole('button', { name: '核对' + title }).click()
    await admin.getByLabel('审核理由').fill('核对撤回后各入口的公开范围')
    try {
      await block(true)
      await admin.getByRole('button', { name: '撤回公开', exact: true }).click()
      await admin.getByRole('button', { name: '确认撤回公开' }).click()
      await expect(admin.getByRole('status').filter({ hasText: '当前为私有' })).toBeVisible()
      expect(await indexed()).toBe(true)
      const hidden = await checkPublic(page, sample, before.token)
      expect(hidden.version).toBeGreaterThan(before.version)
      await expect.poll(() => sql(task), { timeout: 20000 }).toBe('failed')
      expect(await indexed()).toBe(true)
    } finally {
      await block(false)
    }
    sql(
      `UPDATE scholar.index_task SET ready_at=now() WHERE state='failed' AND action='remove' AND update_id IN (SELECT id FROM scholar.update_record WHERE entity_id='${work}');`,
    )
    await expect.poll(() => sql(task), { timeout: 20000 }).toBe('done')
    await expect.poll(indexed).toBe(false)
    await checkPublic(page, sample, before.token)
  } finally {
    await staff.close()
  }
})
