import { isDeepStrictEqual } from 'node:util'
import { expect, test, type Page } from '@playwright/test'
import type { components } from '../../src/api/generated/schema'
import { mockPublicSearch } from './publicSearch'

const account = {
  account_id: crypto.randomUUID(),
  login_name: 'reader77',
  roles: ['researcher'],
} satisfies components['schemas']['Account']

// 仅模拟服务端，浏览器走完整的页面路由、请求客户端和响应校验。
async function mockSession(page: Page, register: boolean) {
  const password = crypto.randomUUID()
  const cookie = crypto.randomUUID()
  const guestToken = crypto.randomUUID()
  const sessionToken = crypto.randomUUID()
  const writes: string[] = []
  const session = { account, expires_at: new Date(Date.now() + 30 * 86400000).toISOString() }
  await page.route('**/api/v1/**', async (route) => {
    const request = route.request()
    const cookies = await request.headerValue('cookie')
    // WebKit 拦截请求时可能还没有附上 Cookie。只在这种情况下查本次 URL 可用的会话。
    const signedIn =
      cookies === null && page.context().browser()?.browserType().name() === 'webkit'
        ? (await page.context().cookies(request.url())).some(
            (item) =>
              item.name === '__Host-sf_session' &&
              item.value === cookie &&
              item.secure &&
              item.httpOnly &&
              item.sameSite === 'Lax',
          )
        : (cookies?.split('; ').includes(`__Host-sf_session=${cookie}`) ?? false)
    const csrf = signedIn ? sessionToken : guestToken
    const method = request.method()
    const path = new URL(request.url()).pathname
    const id = request.headers()['x-request-id'] ?? ''
    const headers = { 'X-Request-Id': id, 'X-Schema-Version': '1.0', 'Cache-Control': 'no-store' }
    const meta = { request_id: id, schema_version: '1.0' }
    if (method === 'GET' && path === '/api/v1/sessions/csrf') {
      return route.fulfill({ headers, json: { ...meta, csrf_token: csrf } })
    }
    if (method === 'GET' && path === '/api/v1/sessions/current') {
      if (signedIn) return route.fulfill({ headers, json: { ...meta, ...session } })
      return route.fulfill({
        status: 401,
        headers: { ...headers, 'WWW-Authenticate': 'Session realm="ScholarFlow"' },
        json: { ...meta, code: 'UNAUTHENTICATED', message: '请登录' },
      })
    }
    if (method === 'GET' && path === '/api/v1/claims')
      return route.fulfill({
        headers,
        json: { ...meta, items: [], page: 1, page_size: 20, total: 0, has_next: false },
      })
    writes.push(method + ' ' + path)
    expect(request.headers()['x-csrf-token'] === csrf).toBe(true)
    if (method === 'POST') {
      const body: unknown = request.postDataJSON()
      const expected = { login_name: account.login_name, password, remember_me: true }
      expect(isDeepStrictEqual(body, expected), '请求只发送登录名、密码和保持登录选项').toBe(true)
      expect(Boolean(request.headers()['idempotency-key'])).toBe(register)
      expect(signedIn).toBe(false)
      return route.fulfill({
        status: 201,
        headers: {
          ...headers,
          Location: '/api/v1/sessions/current',
          'Set-Cookie': `__Host-sf_session=${cookie}; Secure; HttpOnly; SameSite=Lax; Path=/; Max-Age=2592000`,
        },
        json: { ...meta, ...session },
      })
    }
    expect(signedIn).toBe(true)
    return route.fulfill({
      status: 204,
      headers: {
        ...headers,
        'Set-Cookie': '__Host-sf_session=; Secure; HttpOnly; SameSite=Lax; Path=/; Max-Age=0',
      },
    })
  })
  return { writes, password, secrets: [password, cookie, guestToken, sessionToken] }
}

for (const register of [true, false]) {
  const action = register ? '注册' : '登录'
  const logout = register ? '退出当前设备' : '退出所有设备'
  test(`${action}后返回原地址，刷新恢复身份并${logout}`, async ({ page, baseURL }) => {
    const { writes, password, secrets } = await mockSession(page, register)
    const snapshot = await mockPublicSearch(page)
    const path = register ? '/?type=paper&q=图谱#results' : '/researcher/works?tab=open#progress'
    const destination = new URL(path, baseURL ?? 'http://127.0.0.1:5173')
    await page.goto(destination.href)
    if (register) destination.searchParams.set('snapshot_token', snapshot)
    const target = destination.href
    if (register) {
      await expect(page).toHaveURL(target)
      await expect(page.getByRole('article')).toHaveCount(2)
      await page.getByRole('link', { name: '登录', exact: true }).click()
      await expect(page.getByRole('form', { name: '登录' })).toBeVisible()
      await page.getByRole('link', { name: '注册', exact: true }).click()
    }
    // 私有工作区直接转到登录页，并把原地址留在路由状态中。
    if (!register) await expect(page.getByRole('form', { name: '登录' })).toBeVisible()
    // 两页都有登录名和密码。只填写当前操作对应的表单。
    const form = page.getByRole('form', { name: action, exact: true })
    const login = form.getByLabel('登录名', { exact: true })
    const secret = form.getByLabel('密码', { exact: true })
    await login.fill(account.login_name)
    await secret.fill(password)
    if (register) await form.getByLabel('确认密码', { exact: true }).fill(password)
    await form.getByRole('checkbox', { name: '保持登录 30 天' }).check()
    await expect(login).toHaveValue(account.login_name)
    expect((await secret.inputValue()) === password).toBe(true)
    await form.getByRole('button', { name: action, exact: true }).click()
    const submission = register ? 'POST /api/v1/registrations' : 'POST /api/v1/sessions'
    await expect.poll(() => writes).toEqual([submission])
    await expect(page).toHaveURL(target)
    const menu = page.getByRole('button', { name: account.login_name })
    await expect(menu).toBeVisible()
    const persisted = await page.evaluate((values) => {
      const storage = JSON.stringify([localStorage, sessionStorage, history.state, document.cookie])
      return values.some((value) => storage.includes(value))
    }, secrets)
    expect(persisted).toBe(false)
    const restored = page.waitForResponse(
      (response) =>
        response.url().endsWith('/api/v1/sessions/current') && response.status() === 200,
    )
    await page.reload()
    await restored
    await expect(page).toHaveURL(target)
    await expect(menu).toBeVisible()
    if (register) {
      // 返回检索页后，用户可以直接调整关键词并用鼠标再次检索。
      await page.getByRole('searchbox').fill('图谱检索')
      await page.getByRole('button', { name: '检索', exact: true }).click()
      await expect(page).toHaveURL((url) => url.searchParams.get('q') === '图谱检索')
    }
    await menu.click()
    await page.getByRole('button', { name: logout }).click()
    await expect(menu).toHaveCount(0)
    await expect
      .poll(async () => {
        const cookies = await page.context().cookies(target)
        return cookies.some(({ name }) => name === '__Host-sf_session')
      })
      .toBe(false)
    await expect
      .poll(() => writes)
      .toEqual([
        submission,
        register ? 'DELETE /api/v1/sessions/current' : 'DELETE /api/v1/sessions',
      ])
  })
}
