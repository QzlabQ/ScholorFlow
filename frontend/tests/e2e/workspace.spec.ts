import { expect, test } from '@playwright/test'
import type { components } from '../../src/api/generated/schema'
import { mockPublicSearch } from './publicSearch'

test.use({ viewport: { width: 1080, height: 720 } })

const account = {
  account_id: crypto.randomUUID(),
  login_name: 'workspace77',
  roles: ['admin', 'researcher'],
} satisfies components['schemas']['Account']

test.beforeEach(async ({ page }) => {
  const expiresAt = new Date(Date.now() + 2 * 3600000).toISOString()
  await page.route('**/api/v1/sessions/current', (route) => {
    const id = route.request().headers()['x-request-id'] ?? ''
    return route.fulfill({
      headers: { 'X-Request-Id': id, 'X-Schema-Version': '1.0', 'Cache-Control': 'no-store' },
      json: { request_id: id, schema_version: '1.0', account, expires_at: expiresAt },
    })
  })
})

test('检索首页可以进入工作区，切换栏目不继承筛选和页码', async ({ page, baseURL }) => {
  await mockPublicSearch(page)
  await page.goto(new URL('/?type=paper', baseURL ?? 'http://127.0.0.1:5173').href)
  await expect(page.getByRole('article')).toHaveCount(2)
  await page.getByRole('link', { name: '工作区', exact: true }).click()
  await page.getByRole('link', { name: '采集任务' }).click()
  const filter = page.getByRole('textbox', { name: '按编号或名称筛选' })
  await filter.fill('SF-2026')
  await filter.press('Enter')
  await page.getByRole('button', { name: '下一页' }).click()
  await expect(page.getByText('SF-2026-004')).toBeVisible()
  await page.getByRole('link', { name: '成果审核' }).click()
  await expect(filter).toHaveValue('')
  await expect(page.getByText('SF-2026-001')).toBeVisible()
  await expect(page.getByRole('button', { name: '上一页' })).toBeDisabled()
  await expect(page.getByRole('button', { name: '预览错误' })).toBeInViewport()
  await page.getByRole('link', { name: '返回前台' }).click()
  await page.getByRole('button', { name: account.login_name }).click()
  await page.getByRole('link', { name: '个人工作区' }).click()
  await expect(page.getByRole('heading', { name: '个人门户' })).toBeVisible()
})

test('管理员核对账号后停用，取消确认不会发送变更', async ({ page, baseURL }) => {
  const target: components['schemas']['AccountProfile'] = {
    account_id: crypto.randomUUID(),
    login_name: 'reader79',
    display_name: '李老师',
    institution_name: '计算机学院',
    enabled: true,
    roles: ['researcher'],
    version: 2,
  }
  const path = '/api/v1/admin/accounts'
  const csrf = crypto.randomUUID()
  let writes = 0
  await page.route(/\/api\/v1\/(admin\/accounts|sessions\/csrf)/, async (route) => {
    const request = route.request()
    const id = request.headers()['x-request-id'] ?? ''
    const url = new URL(request.url())
    function reply(data: object) {
      return route.fulfill({
        headers: { 'X-Request-Id': id, 'X-Schema-Version': '1.0', 'Cache-Control': 'no-store' },
        json: { request_id: id, schema_version: '1.0', ...data },
      })
    }
    if (url.pathname.endsWith('/csrf')) return reply({ csrf_token: csrf })
    if (url.pathname === path) return reply({ items: [target], page: 1, page_size: 20, total: 1 })
    expect(url.pathname).toBe(path + '/' + target.account_id)
    if (request.method() === 'PATCH') {
      expect(request.headers()['x-csrf-token'] === csrf).toBe(true)
      expect(request.postDataJSON()).toEqual({ enabled: false, expected_version: 2 })
      writes++
      target.enabled = false
      target.version++
    }
    return reply({ account: target })
  })
  await page.goto(new URL('/admin', baseURL ?? 'http://127.0.0.1:5173').href)
  await page.getByRole('link', { name: '账号管理' }).click()
  await page.getByRole('button', { name: target.login_name }).click()
  const disable = page.getByRole('button', { name: '停用账号' })
  await expect(disable).toBeInViewport()
  await disable.click()
  await page.keyboard.press('Escape')
  await expect(page.getByRole('alertdialog')).toHaveCount(0)
  await expect(disable).toBeFocused()
  expect(writes).toBe(0)
  await disable.click()
  await page.getByRole('button', { name: '确认停用' }).click()
  await expect(page.getByRole('button', { name: '启用账号' })).toBeVisible()
  await expect(page.getByRole('table').getByText('已停用')).toBeVisible()
  expect(writes).toBe(1)
})

test('点击遮罩后焦点仍在弹窗中，Esc 关闭并归还焦点', async ({ page, baseURL }) => {
  await page.goto(new URL('/Admin/Tasks/', baseURL ?? 'http://127.0.0.1:5173').href)
  await expect(page.getByRole('heading', { name: '采集任务' })).toBeVisible()
  const trigger = page.getByRole('button', { name: '预览确认操作' })
  await trigger.click()
  const dialog = page.getByRole('alertdialog')
  const cancel = dialog.getByRole('button', { name: '取消' })
  await expect(cancel).toBeFocused()
  await page.mouse.click(20, 20)
  await expect(cancel).toBeFocused()
  for (const key of ['Tab', 'Shift+Tab']) {
    for (let i = 0; i < 5; i++) {
      await page.keyboard.press(key)
      await expect(dialog.locator('button:focus')).toHaveCount(1)
    }
  }
  await page.keyboard.press('Escape')
  await expect(dialog).toHaveCount(0)
  await expect(trigger).toBeFocused()
})
