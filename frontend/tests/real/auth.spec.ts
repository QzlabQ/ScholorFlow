import { randomUUID } from 'node:crypto'
import { spawnSync } from 'node:child_process'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { chromium, expect, test, type Browser, type BrowserContext } from '@playwright/test'

const origin = process.env.SF_REAL_BASE_URL ?? 'https://localhost:5276'
const container = process.env.SF_REAL_DB_CONTAINER ?? ''
const password = process.env.SF_REAL_DB_PASSWORD ?? ''
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
type Identity = { id: string; name: string; secret: string; context: BrowserContext }
type Session = { account: { account_id: string; roles: string[] }; expires_at: string }

function db(statement: string) {
  const result = spawnSync(
    'docker',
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
    { encoding: 'utf8', input: statement, env: { ...process.env, PGPASSWORD: password } },
  )
  if (result.status !== 0) throw new Error('隔离数据库操作失败，请核对测试库及 SQL 约束')
  return result.stdout.trim()
}

async function csrf(context: BrowserContext) {
  const response = await context.request.get(`${origin}/api/v1/sessions/csrf`)
  expect(response.status()).toBe(200)
  return ((await response.json()) as { csrf_token: string }).csrf_token
}

async function write(
  context: BrowserContext,
  method: 'post' | 'patch' | 'put' | 'delete',
  path: string,
  data?: object,
  token?: string,
  key = randomUUID(),
) {
  return context.request[method](`${origin}/api/v1${path}`, {
    data,
    headers: {
      Origin: origin,
      'X-CSRF-Token': token ?? (await csrf(context)),
      'X-Schema-Version': '1.0',
      'Idempotency-Key': key,
    },
  })
}

async function register(browser: Browser, remember = false): Promise<Identity> {
  const context = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  return registerIn(context, remember)
}

async function registerIn(context: BrowserContext, remember = false): Promise<Identity> {
  const name = `issue97_${randomUUID().slice(0, 8)}`
  const secret = `Issue97!${randomUUID()}`
  const response = await write(context, 'post', '/registrations', {
    login_name: name,
    password: secret,
    remember_me: remember,
  })
  expect(response.status(), await response.text()).toBe(201)
  const session = (await response.json()) as Session
  expect(session.account.roles).toEqual(['researcher'])
  expect(uuid.test(session.account.account_id)).toBe(true)
  return { id: session.account.account_id, name, secret, context }
}

async function login(context: BrowserContext, account: Identity, remember = false) {
  const response = await write(context, 'post', '/sessions', {
    login_name: account.name,
    password: account.secret,
    remember_me: remember,
  })
  expect(response.status(), await response.text()).toBe(201)
  return (await response.json()) as Session
}

async function current(context: BrowserContext) {
  return context.request.get(`${origin}/api/v1/sessions/current`)
}

test.beforeAll(async ({ browser }) => {
  if (container !== 'scholarflow-issue97-postgres-test-1' || !password)
    throw new Error('仅允许连接 Issue #97 的隔离 PostgreSQL')
  const inspected = spawnSync(
    'docker',
    ['inspect', '-f', '{{index .Config.Labels "com.docker.compose.project"}}', container],
    { encoding: 'utf8' },
  )
  expect(inspected.status).toBe(0)
  expect(inspected.stdout.trim()).toBe('scholarflow-issue97')
  expect(db('SELECT current_database();')).toBe('scholarflow_test')
  const sentinel = await register(browser)
  try {
    expect(db(`SELECT count(*) FROM scholar.user_account WHERE id='${sentinel.id}';`)).toBe('1')
  } finally {
    await sentinel.context.close()
  }
})

test('E2E-02 / T-31 T-32：注册后重开浏览器，核对期限、重复注册和服务端到期', async () => {
  const directory = mkdtempSync(join(tmpdir(), 'scholarflow-issue97-a-'))
  let context = await chromium.launchPersistentContext(directory, {
    baseURL: origin,
    ignoreHTTPSErrors: true,
    headless: true,
  })
  try {
    const page = await context.newPage()
    await page.goto('/register')
    const form = page.getByRole('form', { name: '注册' })
    const name = `issue97_${randomUUID().slice(0, 8)}`
    const secret = `Issue97!${randomUUID()}`
    await form.getByLabel('登录名').fill(name)
    await form.getByLabel('密码', { exact: true }).fill(secret)
    await form.getByRole('textbox', { name: '确认密码' }).fill(secret)
    await form.getByRole('button', { name: '注册' }).click()
    await expect(page.getByRole('button', { name })).toBeVisible()
    const first = await current(context)
    expect(first.status()).toBe(200)
    const session = (await first.json()) as Session
    expect(session.account.roles).toEqual(['researcher'])
    const expires = new Date(session.expires_at).getTime()
    expect(expires - Date.now()).toBeGreaterThan(6.9 * 86400000)
    expect(expires - Date.now()).toBeLessThan(7.1 * 86400000)
    expect(
      db(`SELECT count(*) FROM scholar.user_account WHERE id='${session.account.account_id}';`),
    ).toBe('1')
    const duplicate = await write(context, 'post', '/registrations', {
      login_name: name.toUpperCase(),
      password: secret,
    })
    expect(duplicate.status()).toBe(409)
    const elevated = await write(context, 'post', '/registrations', {
      login_name: `${name}_extra`,
      password: secret,
      roles: ['admin'],
    })
    expect(elevated.status()).toBe(400)
    await context.close()
    context = await chromium.launchPersistentContext(directory, {
      baseURL: origin,
      ignoreHTTPSErrors: true,
      headless: true,
    })
    const reopened = await context.newPage()
    await reopened.goto('/researcher/account')
    await expect(reopened.getByRole('button', { name })).toBeVisible()
    const restored = await current(context)
    expect(restored.status()).toBe(200)
    expect(((await restored.json()) as Session).expires_at).toBe(session.expires_at)
    const cookies = await context.cookies(origin)
    const sessionCookie = cookies.find((cookie) => cookie.name === '__Host-sf_session')
    expect(sessionCookie?.secure).toBe(true)
    expect(sessionCookie?.httpOnly).toBe(true)
    expect(sessionCookie?.sameSite).toBe('Lax')
    expect(Math.abs((sessionCookie?.expires ?? 0) * 1000 - expires)).toBeLessThan(5000)
    await context.clearCookies({ name: '__Host-sf_session' })
    expect((await current(context)).status()).toBe(401)
    const relogin = await write(context, 'post', '/sessions', {
      login_name: name,
      password: secret,
    })
    expect(relogin.status()).toBe(201)
    db(`UPDATE scholar.access_session SET expires_at=issued_at+interval '1 millisecond'
      WHERE account_id='${session.account.account_id}' AND revoked_at IS NULL;`)
    expect((await current(context)).status()).toBe(401)
  } finally {
    await context.close()
    rmSync(directory, { recursive: true, force: true })
  }
})

test('E2E-03 / T-33 T-36：双设备退出、资料版本冲突及改密撤销', async ({ browser }) => {
  const firstDirectory = mkdtempSync(join(tmpdir(), 'scholarflow-issue97-device-a-'))
  const secondDirectory = mkdtempSync(join(tmpdir(), 'scholarflow-issue97-device-b-'))
  const first = await chromium.launchPersistentContext(firstDirectory, {
    baseURL: origin,
    ignoreHTTPSErrors: true,
    headless: true,
  })
  const other = await chromium.launchPersistentContext(secondDirectory, {
    baseURL: origin,
    ignoreHTTPSErrors: true,
    headless: true,
  })
  const account = await registerIn(first)
  const unaffected = await register(browser)
  try {
    await login(other, account)
    expect((await current(other)).status()).toBe(200)
    expect((await write(account.context, 'delete', '/sessions/current')).status()).toBe(204)
    expect((await current(account.context)).status()).toBe(401)
    expect((await current(other)).status()).toBe(200)
    await login(account.context, account)
    const profileResponse = await account.context.request.get(`${origin}/api/v1/accounts/me`)
    expect(profileResponse.status()).toBe(200)
    const profile = ((await profileResponse.json()) as { account: { version: number } }).account
    const changed = await write(account.context, 'patch', '/accounts/me', {
      expected_version: profile.version,
      display_name: `联调账号${randomUUID().slice(0, 6)}`,
    })
    expect(changed.status(), await changed.text()).toBe(200)
    expect(
      (
        await write(account.context, 'patch', '/accounts/me', {
          expected_version: profile.version,
          institution_name: '示例大学',
        })
      ).status(),
    ).toBe(409)
    expect(
      (
        await write(account.context, 'patch', '/accounts/me', {
          expected_version: profile.version + 1,
          roles: ['admin'],
        })
      ).status(),
    ).toBe(400)
    const next = ((await changed.json()) as { account: { version: number; roles: string[] } })
      .account
    expect(next.roles).toEqual(['researcher'])
    const newSecret = `Issue97!${randomUUID()}`
    const passwordChange = await write(account.context, 'put', '/accounts/me/password', {
      expected_version: next.version,
      current_password: account.secret,
      new_password: newSecret,
    })
    expect(passwordChange.status(), await passwordChange.text()).toBe(200)
    expect((await current(account.context)).status()).toBe(401)
    expect((await current(other)).status()).toBe(401)
    expect((await current(unaffected.context)).status()).toBe(200)
    const oldLogin = await write(other, 'post', '/sessions', {
      login_name: account.name,
      password: account.secret,
    })
    expect(oldLogin.status()).toBe(401)
    const newLogin = await write(other, 'post', '/sessions', {
      login_name: account.name,
      password: newSecret,
    })
    expect(newLogin.status()).toBe(201)
    expect((await write(other, 'delete', '/sessions')).status()).toBe(204)
    expect((await current(other)).status()).toBe(401)
  } finally {
    await account.context.close()
    await other.close()
    await unaffected.context.close()
    rmSync(firstDirectory, { recursive: true, force: true })
    rmSync(secondDirectory, { recursive: true, force: true })
  }
})

test('T-32 T-35：保持登录期限、防伪及未知账号响应', async ({ browser }) => {
  const account = await register(browser, true)
  const guest = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  try {
    const session = await current(account.context)
    const body = (await session.json()) as Session
    expect(new Date(body.expires_at).getTime() - Date.now()).toBeGreaterThan(29.9 * 86400000)
    const noCsrf = await guest.request.post(`${origin}/api/v1/sessions`, {
      data: { login_name: account.name, password: account.secret },
      headers: { Origin: origin, 'X-Schema-Version': '1.0' },
    })
    expect(noCsrf.status()).toBe(403)
    const foreign = await write(
      guest,
      'post',
      '/sessions',
      {
        login_name: account.name,
        password: account.secret,
      },
      await csrf(account.context),
    )
    expect(foreign.status()).toBe(403)
    const unknown = await write(guest, 'post', '/sessions', {
      login_name: `missing_${randomUUID().slice(0, 8)}`,
      password: account.secret,
    })
    expect(unknown.status()).toBe(401)
  } finally {
    await account.context.close()
    await guest.close()
  }
})

test('T-34：管理员变更角色与状态会撤销旧会话，旧版本和最后管理员保护生效', async ({ browser }) => {
  const bootstrap = await register(browser)
  const target = await register(browser)
  const targetDevice = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  const adminContext = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  try {
    db(
      `UPDATE scholar.user_account SET roles=ARRAY['admin','researcher'] WHERE id='${bootstrap.id}';`,
    )
    const adminSession = await login(adminContext, bootstrap)
    expect(new Date(adminSession.expires_at).getTime() - Date.now()).toBeGreaterThan(1.9 * 3600000)
    expect(new Date(adminSession.expires_at).getTime() - Date.now()).toBeLessThan(2.1 * 3600000)
    await login(targetDevice, target)
    expect(
      (await target.context.request.get(`${origin}/api/v1/admin/accounts/${target.id}`)).status(),
    ).toBe(403)
    const get = await adminContext.request.get(`${origin}/api/v1/admin/accounts/${target.id}`)
    expect(get.status()).toBe(200)
    const initial = ((await get.json()) as { account: { version: number } }).account
    const role = await write(adminContext, 'patch', `/admin/accounts/${target.id}`, {
      expected_version: initial.version,
      roles: ['reviewer', 'researcher'],
    })
    expect(role.status(), await role.text()).toBe(200)
    expect((await current(target.context)).status()).toBe(401)
    expect((await current(targetDevice)).status()).toBe(401)
    const afterRole = ((await role.json()) as { account: { version: number; roles: string[] } })
      .account
    expect(afterRole.roles).toContain('reviewer')
    expect(
      (
        await write(adminContext, 'patch', `/admin/accounts/${target.id}`, {
          expected_version: initial.version,
          enabled: false,
        })
      ).status(),
    ).toBe(409)
    const disable = await write(adminContext, 'patch', `/admin/accounts/${target.id}`, {
      expected_version: afterRole.version,
      enabled: false,
    })
    expect(disable.status(), await disable.text()).toBe(200)
    const disabled = ((await disable.json()) as { account: { version: number; enabled: boolean } })
      .account
    expect(disabled.enabled).toBe(false)
    expect(
      (
        await write(targetDevice, 'post', '/sessions', {
          login_name: target.name,
          password: target.secret,
        })
      ).status(),
    ).toBe(401)
    const enabled = await write(adminContext, 'patch', `/admin/accounts/${target.id}`, {
      expected_version: disabled.version,
      enabled: true,
    })
    expect(enabled.status(), await enabled.text()).toBe(200)
    expect((await current(targetDevice)).status()).toBe(401)
    const restored = await login(targetDevice, target)
    expect(restored.account.roles).toContain('reviewer')
    expect(new Date(restored.expires_at).getTime() - Date.now()).toBeLessThan(2.1 * 3600000)
    const enabledVersion = ((await enabled.json()) as { account: { version: number } }).account
      .version
    const resetSecret = `Issue97!${randomUUID()}`
    const reset = await write(adminContext, 'put', `/admin/accounts/${target.id}/password`, {
      expected_version: enabledVersion,
      new_password: resetSecret,
    })
    expect(reset.status(), await reset.text()).toBe(200)
    expect((await current(targetDevice)).status()).toBe(401)
    expect(
      (
        await write(targetDevice, 'post', '/sessions', {
          login_name: target.name,
          password: target.secret,
        })
      ).status(),
    ).toBe(401)
    const resetLogin = await write(targetDevice, 'post', '/sessions', {
      login_name: target.name,
      password: resetSecret,
    })
    expect(resetLogin.status()).toBe(201)
    db(`UPDATE scholar.user_account SET roles=array_remove(roles,'admin')
      WHERE id<>'${bootstrap.id}' AND 'admin'=ANY(roles);`)
    expect(
      db(`SELECT count(*) FROM scholar.user_account WHERE enabled AND 'admin'=ANY(roles);`),
    ).toBe('1')
    const own = await adminContext.request.get(`${origin}/api/v1/admin/accounts/${bootstrap.id}`)
    expect(own.status()).toBe(200)
    const adminVersion = ((await own.json()) as { account: { version: number } }).account.version
    const lastAdmin = await write(adminContext, 'patch', `/admin/accounts/${bootstrap.id}`, {
      expected_version: adminVersion,
      roles: ['researcher'],
    })
    expect(lastAdmin.status(), await lastAdmin.text()).toBe(409)
    expect(
      db(`SELECT count(*) FROM scholar.user_account WHERE enabled AND 'admin'=ANY(roles);`),
    ).toBe('1')
  } finally {
    await bootstrap.context.close()
    await target.context.close()
    await targetDevice.close()
    await adminContext.close()
  }
})

test('T-35：登录和改密分别限流，其他账号不受影响', async ({ browser }) => {
  const account = await register(browser)
  const other = await register(browser)
  const guest = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  const secondDevice = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  try {
    await login(secondDevice, account)
    for (let index = 0; index < 5; index++) {
      const failed = await write(guest, 'post', '/sessions', {
        login_name: account.name,
        password: 'WrongSecret#2026',
      })
      expect(failed.status()).toBe(401)
    }
    const limitedLogin = await write(guest, 'post', '/sessions', {
      login_name: account.name,
      password: account.secret,
    })
    expect(limitedLogin.status()).toBe(429)
    expect(Number(limitedLogin.headers()['retry-after'])).toBeGreaterThan(0)
    expect(
      (
        await write(guest, 'post', '/sessions', {
          login_name: other.name,
          password: other.secret,
        })
      ).status(),
    ).toBe(201)
    const same = await write(account.context, 'put', '/accounts/me/password', {
      expected_version: 1,
      current_password: account.secret,
      new_password: account.secret,
    })
    expect(same.status()).toBe(400)
    const replacement = `Issue97!${randomUUID()}`
    for (let index = 0; index < 5; index++) {
      const failed = await write(account.context, 'put', '/accounts/me/password', {
        expected_version: 1,
        current_password: 'WrongSecret#2026',
        new_password: replacement,
      })
      expect(failed.status()).toBe(401)
    }
    const limitedChange = await write(secondDevice, 'put', '/accounts/me/password', {
      expected_version: 1,
      current_password: account.secret,
      new_password: replacement,
    })
    expect(limitedChange.status()).toBe(429)
    expect(Number(limitedChange.headers()['retry-after'])).toBeGreaterThan(0)
    expect((await current(other.context)).status()).toBe(200)
  } finally {
    await account.context.close()
    await other.context.close()
    await guest.close()
    await secondDevice.close()
  }
})

test('E2E-03：两套真实浏览器配置经页面修改资料和密码', async () => {
  const firstDirectory = mkdtempSync(join(tmpdir(), 'scholarflow-issue97-ui-a-'))
  const secondDirectory = mkdtempSync(join(tmpdir(), 'scholarflow-issue97-ui-b-'))
  const first = await chromium.launchPersistentContext(firstDirectory, {
    baseURL: origin,
    ignoreHTTPSErrors: true,
    headless: true,
  })
  const second = await chromium.launchPersistentContext(secondDirectory, {
    baseURL: origin,
    ignoreHTTPSErrors: true,
    headless: true,
  })
  try {
    const account = await registerIn(first)
    await login(second, account)
    const firstPage = await first.newPage()
    const secondPage = await second.newPage()
    await firstPage.goto('/researcher/account')
    await secondPage.goto('/researcher/account')
    await expect(firstPage.getByRole('heading', { name: '个人资料与账号安全' })).toBeVisible()
    const marker = `联调${randomUUID().slice(0, 6)}`
    await firstPage.getByRole('textbox', { name: '显示名' }).fill(marker)
    await firstPage.getByRole('button', { name: '保存资料' }).click()
    await expect(firstPage.getByRole('status').filter({ hasText: '个人资料已保存' })).toBeVisible()
    await secondPage.reload()
    await expect(secondPage.getByRole('textbox', { name: '显示名' })).toHaveValue(marker)
    const replacement = `Issue97!${randomUUID()}`
    await firstPage.getByRole('textbox', { name: '原密码' }).fill(account.secret)
    await firstPage.getByRole('textbox', { name: '新密码', exact: true }).fill(replacement)
    await firstPage.getByRole('textbox', { name: '再次输入新密码' }).fill(replacement)
    await firstPage.getByRole('button', { name: '更改密码并退出设备' }).click()
    await expect.poll(async () => (await current(first)).status()).toBe(401)
    await expect.poll(async () => (await current(second)).status()).toBe(401)
    const relogin = await write(second, 'post', '/sessions', {
      login_name: account.name,
      password: replacement,
    })
    expect(relogin.status()).toBe(201)
  } finally {
    await first.close()
    await second.close()
    rmSync(firstDirectory, { recursive: true, force: true })
    rmSync(secondDirectory, { recursive: true, force: true })
  }
})

test('T-31：注册响应丢失后重试同一请求，不增加账号或会话', async ({ browser }) => {
  const guest = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  try {
    const name = `issue97_${randomUUID().slice(0, 8)}`
    const secret = `Issue97!${randomUUID()}`
    const key = randomUUID()
    const payload = { login_name: name, password: secret }
    const first = await write(guest, 'post', '/registrations', payload, undefined, key)
    expect(first.status()).toBe(201)
    const accountId = ((await first.json()) as Session).account.account_id
    expect((await current(guest)).status()).toBe(200)
    const sessionCount = db(
      `SELECT count(*) FROM scholar.access_session WHERE account_id='${accountId}';`,
    )
    const replay = await write(guest, 'post', '/registrations', payload, undefined, key)
    expect(replay.status()).toBe(409)
    expect(replay.headers()['set-cookie']).toBeUndefined()
    expect(db(`SELECT count(*) FROM scholar.user_account WHERE id='${accountId}';`)).toBe('1')
    expect(db(`SELECT count(*) FROM scholar.access_session WHERE account_id='${accountId}';`)).toBe(
      sessionCount,
    )
  } finally {
    await guest.close()
  }
})
