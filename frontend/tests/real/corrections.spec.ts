import { randomUUID } from 'node:crypto'
import { spawnSync } from 'node:child_process'
import { expect, test, type Browser, type BrowserContext } from '@playwright/test'

import { publicMarker } from './public-marker'

const origin = process.env.SF_REAL_BASE_URL ?? 'https://localhost:5173'
const container = process.env.SF_REAL_DB_CONTAINER ?? ''
const password = process.env.SF_REAL_DB_PASSWORD ?? ''
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

type Account = { context: BrowserContext; id: string; name: string; secret: string }

function assertUuid(value: string): string {
  if (!uuid.test(value)) throw new Error('测试编号不是 UUID')
  return value
}

function docker(args: string[], input?: string) {
  const result = spawnSync('docker', args, {
    encoding: 'utf8',
    input,
    env: { ...process.env, PGPASSWORD: password },
  })
  if (result.status !== 0) throw new Error(`隔离数据库操作失败：${result.stderr.trim()}`)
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

async function write(context: BrowserContext, path: string, data: object, key = randomUUID()) {
  return context.request.post(`${origin}/api/v1${path}`, {
    data,
    headers: {
      Origin: origin,
      'X-CSRF-Token': await csrf(context),
      'Idempotency-Key': key,
      'X-Schema-Version': '1.0',
    },
  })
}

async function register(browser: Browser): Promise<Account> {
  const context = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  const name = `issue103_${randomUUID().slice(0, 8)}`
  const secret = randomUUID()
  const response = await write(context, '/registrations', {
    login_name: name,
    password: secret,
  })
  expect(response.status()).toBe(201)
  const body = (await response.json()) as { account: { account_id: string } }
  return { context, name, secret, id: assertUuid(body.account.account_id) }
}

async function admin(browser: Browser): Promise<Account> {
  const account = await register(browser)
  sql(`UPDATE scholar.user_account SET roles=ARRAY['admin','researcher'] WHERE id='${account.id}';`)
  await account.context.close()
  const context = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  const response = await write(context, '/sessions', {
    login_name: account.name,
    password: account.secret,
    remember_me: false,
  })
  expect(response.status()).toBe(201)
  const current = await context.request.get(`${origin}/api/v1/sessions/current`)
  expect(((await current.json()) as { account: { roles: string[] } }).account.roles).toContain(
    'admin',
  )
  return { ...account, context }
}

test.use({ screenshot: 'off', trace: 'off', video: 'off' })

test.beforeAll(async () => {
  if (container !== 'scholarflow-issue103-postgres-test-1' || !password) {
    throw new Error('请只连接 scholarflow-issue103 的隔离 PostgreSQL 容器')
  }
  const project = docker([
    'inspect',
    '-f',
    '{{index .Config.Labels "com.docker.compose.project"}}',
    container,
  ])
  if (project !== 'scholarflow-issue103') throw new Error('数据库容器不属于 Issue #103 隔离项目')
  expect(sql('SELECT current_database();')).toBe('scholarflow_test')
})

async function institution(context: BrowserContext) {
  const name = '联调机构' + publicMarker()
  const id = assertUuid(
    sql(`WITH src AS (
 INSERT INTO scholar.data_source(source_name,endpoint,license_note)
 VALUES ('${name}','https://example.org/${name}','synthetic') RETURNING id
), rec AS (
 INSERT INTO scholar.source_record(source_id,source_record_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
 SELECT id,'103','https://example.org/institution',now(),now(),'synthetic','issue103/${name}',repeat('c',64) FROM src RETURNING id
), inst AS (
 INSERT INTO scholar.institution(name,is_public) VALUES ('${name}',true) RETURNING id
) INSERT INTO scholar.profile_source(institution_id,record_id,display_allowed)
 SELECT inst.id,rec.id,true FROM inst CROSS JOIN rec RETURNING institution_id;`),
  )
  const response = await context.request.get('/api/v1/institutions/' + id)
  expect(response.status()).toBe(200)
  expect((await response.json()).institution.name).toBe(name)
  return { id, name }
}

for (const accept of [true, false]) {
  test('E2E-09 机构资料纠错' + (accept ? '采纳' : '驳回'), async ({ browser, context }) => {
    const { id, name } = await institution(context)
    const reporter = await register(browser)
    try {
      const page = await reporter.context.newPage()
      const path = '/institutions/' + id
      await page.goto(path)
      await page.getByRole('link', { name: '机构资料纠错' }).click()
      await page.getByLabel('问题说明').fill('请按机构官网核实名称')
      await page.getByLabel('证据网址').fill('https://example.org/institution')
      const created = page.waitForResponse(
        (r) => r.url().endsWith('/api/v1/corrections') && r.request().method() === 'POST',
      )
      await page.getByRole('button', { name: '提交纠错' }).click()
      const response = await created
      expect(response.status()).toBe(201)
      const receipt = assertUuid((await response.json()).receipt_no)
      const token = await response.headerValue('receipt-token')
      if (!token) throw new Error('未收到回执凭据')
      const lookup = '/api/v1/receipts/' + receipt
      const wrong = await context.request.get(lookup, {
        headers: { 'Receipt-Token': randomUUID() },
      })
      expect(wrong.status()).toBe(404)
      const caseId = assertUuid(
        sql(
          `SELECT id FROM scholar.correction_request WHERE target_id='${id}' AND receipt_no='${receipt}' AND reporter_id='${reporter.id}' AND expected_version=1;`,
        ),
      )
      const staff = await admin(browser)
      try {
        const editor = await staff.context.newPage()
        await editor.goto('/admin/corrections')
        await editor
          .getByRole('listitem')
          .filter({ hasText: receipt })
          .getByRole('button', { name: '查看申请' })
          .click()
        const decide = async (action: string) => {
          await editor.getByRole('textbox', { name: '办理意见' }).fill('已核实机构名称及出处')
          await editor.getByRole('button', { name: action, exact: true }).click()
          await editor.getByRole('button', { name: '确认提交' }).click()
        }
        await decide('受理')
        await expect(editor.getByText('原始申请 · 处理中')).toBeVisible()
        if (accept) {
          await editor.getByLabel('修订名称').check()
          await editor.getByLabel('名称新值').fill(name + '新')
          await decide('保存修订草案')
          await expect(editor.getByText(/已存草案/)).toBeVisible()
        }
        await decide(accept ? '采纳' : '驳回')
        const status = accept ? '已采纳' : '已驳回'
        await expect(editor.getByText('原始申请 · ' + status)).toBeVisible()
        const limited = await context.request.get(lookup, { headers: { 'Receipt-Token': token } })
        expect(limited.status()).toBe(200)
        const result = await limited.json()
        expect(result.state).toBe(accept ? 'accepted' : 'rejected')
        expect(result).not.toHaveProperty('reason')
        expect(result).not.toHaveProperty('reporter_id')
        const expected = accept ? name + '新' : name
        expect(sql(`SELECT name,version FROM scholar.institution WHERE id='${id}';`)).toBe(
          expected + '|' + (accept ? 2 : 1),
        )
        await page.goto(path)
        await expect(page.getByRole('heading', { name: expected, exact: true })).toBeVisible()
        await page.goto('/researcher/messages')
        const notice = page
          .getByRole('listitem')
          .filter({ hasText: caseId })
          .filter({ hasText: status })
        await expect(notice).toContainText('未读')
        await notice.getByRole('button', { name: '标为已读' }).click()
        await expect(notice).toContainText('阅读于')
        await editor.goto('/researcher/messages')
        await expect(editor.getByText('暂无消息')).toBeVisible()
      } finally {
        await staff.context.close()
      }
    } finally {
      await reporter.context.close()
    }
  })
}
