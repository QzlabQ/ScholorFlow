import { expect, test } from '@playwright/test'

test.use({ viewport: { width: 1080, height: 720 } })

test('切换身份后清除访客回执和上一账号的申请详情', async ({ page, baseURL }) => {
  const receipt = crypto.randomUUID()
  const secret = crypto.randomUUID()
  const accounts = { reader_a: crypto.randomUUID(), reader_b: crypto.randomUUID() }
  const expires = new Date(Date.now() + 3_600_000).toISOString()
  let login: keyof typeof accounts | null = null
  const detail = {
    correction_id: crypto.randomUUID(),
    state: 'submitted',
    target_type: 'achievement',
    target_id: crypto.randomUUID(),
    issue_type: 'metadata',
    expected_version: 2,
    created_at: '2026-12-01T00:00:00Z',
  }
  const ownReceipt = crypto.randomUUID()
  const reason = '请核对论文出版年份'
  const headerChecks: boolean[] = []
  let leaked = false

  page.on('request', (request) => {
    leaked ||= request.url().includes(secret)
    const header = request.headers()['receipt-token']
    if (header !== undefined) {
      headerChecks.push(
        !login && request.url().endsWith('/receipts/' + receipt) && header === secret,
      )
    }
  })
  await page.route('**/api/v1/**', (route) => {
    const request = route.request()
    const { pathname, searchParams } = new URL(request.url())
    const id = request.headers()['x-request-id'] ?? ''
    if (!id || request.method() !== 'GET') return route.abort()
    function reply(data: object, status = 200) {
      return route.fulfill({
        status,
        headers: {
          'X-Request-Id': id,
          'X-Schema-Version': '1.0',
          'Cache-Control': 'no-store',
          ...(status === 401 && { 'WWW-Authenticate': 'Session realm="ScholarFlow"' }),
        },
        json: { request_id: id, schema_version: '1.0', ...data },
      })
    }
    if (pathname === '/api/v1/sessions/current') {
      if (!login) return reply({ code: 'UNAUTHENTICATED', message: '请登录' }, 401)
      const account = { account_id: accounts[login], login_name: login, roles: ['researcher'] }
      return reply({ account, expires_at: expires })
    }
    if (pathname === '/api/v1/receipts/' + receipt && !login)
      return reply({ receipt_no: receipt, state: 'processing' })
    if (
      pathname === '/api/v1/corrections' &&
      login &&
      searchParams.get('reporter_only') === 'true'
    ) {
      const items = login === 'reader_a' ? [{ ...detail, receipt_no: ownReceipt }] : []
      return reply({ items, total: items.length, page: 1, page_size: 10, has_next: false })
    }
    if (pathname === '/api/v1/corrections/' + detail.correction_id && login === 'reader_a')
      return reply({ ...detail, reason, evidence_url: 'https://example.org/paper' })
    return route.abort()
  })

  async function checkPrivacy() {
    const stored = await page.evaluate((value) => {
      return [location.href, JSON.stringify(localStorage), JSON.stringify(sessionStorage)].some(
        (text) => text.includes(value),
      )
    }, secret)
    expect(stored || leaked).toBe(false)
    expect(headerChecks).toEqual([true])
  }

  await page.goto(baseURL ?? 'http://127.0.0.1:5173')
  await page.getByRole('link', { name: '纠错与申诉' }).click()
  await expect(page.getByRole('button', { name: '提交纠错' })).toBeInViewport()
  await page.getByRole('link', { name: '回执查询', exact: true }).click()
  const number = page.getByLabel('回执号', { exact: true })
  const token = page.getByLabel('私密凭据', { exact: true })
  await number.fill(receipt)
  await token.fill(secret)
  await page.getByRole('button', { name: '查询进度' }).click()
  await expect(page.getByText('处理中', { exact: true })).toBeVisible()
  await checkPrivacy()

  login = 'reader_a'
  await page.evaluate(() => window.dispatchEvent(new Event('focus')))
  await expect(page.getByText('当前账号 · reader_a')).toBeVisible()
  await expect(number).toHaveValue('')
  expect((await token.inputValue()).length).toBe(0)
  await expect(page.getByText(receipt)).toHaveCount(0)
  await page.getByRole('link', { name: '我的申请' }).click()
  await expect(page.getByText(ownReceipt)).toBeVisible()
  await page.getByRole('button', { name: '查看详情' }).click()
  await expect(page.getByText(reason)).toBeVisible()

  login = 'reader_b'
  await page.evaluate(() => window.dispatchEvent(new Event('focus')))
  await expect(page.getByText('当前账号 · reader_b')).toBeVisible()
  await expect(page.getByText('你还没有提交纠错或申诉。')).toBeVisible()
  await expect(page.getByText(ownReceipt)).toHaveCount(0)
  await expect(page.getByText(reason)).toHaveCount(0)
  await checkPrivacy()
})
