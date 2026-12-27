import { expect, it } from 'vitest'
import { createApiClient } from './client'
import { createMockFetch } from './mock'

const me = '/api/v1/accounts/me'
const session = '/api/v1/sessions/current'

async function csrf(mock: typeof fetch): Promise<string> {
  const response = await mock('/api/v1/sessions/csrf')
  const body: unknown = await response.json()
  if (
    !body ||
    typeof body !== 'object' ||
    !('csrf_token' in body) ||
    typeof body.csrf_token !== 'string'
  ) {
    throw new Error('模拟响应缺少防伪值')
  }
  expect(response.status).toBe(200)
  expect(body.csrf_token.length).toBeGreaterThanOrEqual(32)
  return body.csrf_token
}

it.each([
  ['success', 200, { account: { roles: ['researcher'] } }],
  ['conflict', 200, { account: { roles: ['researcher'] } }],
  ['expired', 401, { code: 'UNAUTHENTICATED' }],
  ['unavailable', 503, { code: 'SERVICE_UNAVAILABLE' }],
] as const)(
  '%s 场景可以取得防伪值，响应头与正文的追踪信息一致',
  async (scenario, status, expected) => {
    const mock = createMockFetch(scenario)
    await csrf(mock)
    const id = crypto.randomUUID()
    const request = new Request(new URL(session, 'https://mock.example.invalid'), {
      headers: { 'X-Request-Id': id },
    })
    const response = await mock(request)
    expect(response.status).toBe(status)
    expect(response.headers.get('X-Request-Id')).toBe(id)
    expect(response.headers.get('X-Schema-Version')).toBe('1.0')
    expect(response.headers.get('Cache-Control')).toBe('no-store')
    expect(await response.json()).toMatchObject({
      request_id: id,
      schema_version: '1.0',
      ...expected,
    })
    if (scenario === 'expired') {
      expect(response.headers.get('WWW-Authenticate')).toBe('Session realm="ScholarFlow"')
    }
  },
)

async function profileEditor(mock: typeof fetch) {
  const token = await csrf(mock)
  return (body: unknown, key: string = crypto.randomUUID(), requestId = crypto.randomUUID()) =>
    mock(me, {
      method: 'PATCH',
      headers: {
        'Content-Type': 'application/json',
        'X-CSRF-Token': token,
        'Idempotency-Key': key,
        'X-Request-Id': requestId,
      },
      body: JSON.stringify(body),
    })
}

it('按版本保存并重新读取个人资料，省略的字段保留，传入 null 时清除', async () => {
  const mock = createMockFetch('conflict')
  const patch = await profileEditor(mock)
  expect((await mock(me, { method: 'PATCH' })).status).toBe(403)
  expect((await patch({ expected_version: 2, roles: ['admin'] })).status).toBe(400)
  const stale = await patch({ expected_version: 1, display_name: '旧稿' })
  expect(stale.status).toBe(409)
  expect(await stale.json()).toMatchObject({ code: 'CONFLICT', current_version: 2 })
  expect(await (await mock(me)).json()).toMatchObject({ account: { version: 2 } })
  const saved = await patch({
    expected_version: 2,
    display_name: '模拟作者',
    institution_name: '模拟大学',
  })
  expect(await saved.json()).toMatchObject({
    account: { version: 3, institution_name: '模拟大学' },
  })
  await patch({ expected_version: 3, institution_name: null })
  const result: unknown = await (await mock(me)).json()
  expect(result).toMatchObject({ account: { display_name: '模拟作者', version: 4 } })
  expect(result).not.toHaveProperty('account.institution_name')
  expect(await (await createMockFetch('success')(me)).json()).toMatchObject({
    account: { version: 1 },
  })
})

it.each(['a@a..b', 'user@-'])('模拟资料拒绝非法邮箱 %s 并保留原有资料', async (email) => {
  const mock = createMockFetch('success')
  const api = createApiClient({ fetch: mock })
  const patch = await profileEditor(mock)
  const original = await api.get('/accounts/me')
  expect((await patch({ expected_version: 1, email })).status).toBe(400)
  const current = await api.get('/accounts/me')
  expect(current.data.account).toEqual(original.data.account)
})

it('模拟资料按 Unicode 码点校验显示名的 80 字符上限', async () => {
  const mock = createMockFetch('success')
  const patch = await profileEditor(mock)
  const name = '𠮷'.repeat(80)
  expect((await patch({ expected_version: 1, display_name: name + '甲' })).status).toBe(400)
  expect((await patch({ expected_version: 1, display_name: name })).status).toBe(200)
  const api = createApiClient({ fetch: mock })
  await expect(api.get('/accounts/me')).resolves.toMatchObject({
    data: { account: { display_name: name, version: 2 } },
  })
})

it('同键重试返回首次成功时的快照和本次请求编号，不覆盖后续修改', async () => {
  const mock = createMockFetch('success')
  const patch = await profileEditor(mock)
  const key = crypto.randomUUID()
  const original = await patch({ expected_version: 1, display_name: '模拟作者甲' }, key)
  expect(original.status).toBe(200)
  const latest = await patch({ expected_version: 2, display_name: '模拟作者乙' })
  expect(latest.status).toBe(200)

  const requestId = crypto.randomUUID()
  const replay = await patch(
    { display_name: '模拟作者甲', expected_version: 1 },
    key.toUpperCase(),
    requestId,
  )
  expect(replay.status).toBe(200)
  expect(replay.headers.get('X-Request-Id')).toBe(requestId)
  expect(await replay.json()).toEqual({ ...(await original.json()), request_id: requestId })
  expect(await (await mock(me)).json()).toMatchObject({
    account: { display_name: '模拟作者乙', version: 3 },
  })
})

it('重放前检查防伪值、请求键和输入，同键更换内容返回冲突', async () => {
  const mock = createMockFetch('success')
  const patch = await profileEditor(mock)
  const key = crypto.randomUUID()
  const edit = { expected_version: 1, display_name: '模拟作者' }
  expect((await patch(edit, 'invalid')).status).toBe(400)
  expect((await patch(edit, key)).status).toBe(200)
  const missingToken = await mock(me, {
    method: 'PATCH',
    headers: { 'Idempotency-Key': key },
    body: JSON.stringify(edit),
  })
  expect(missingToken.status).toBe(403)
  expect((await patch({ ...edit, roles: ['admin'] }, key)).status).toBe(400)
  const changed = await patch({ expected_version: 2, display_name: '其他名称' }, key)
  expect(changed.status).toBe(409)
  expect(await changed.json()).toMatchObject({ code: 'CONFLICT' })
  expect((await patch(edit, key)).status).toBe(200)
  expect(await (await mock(me)).json()).toMatchObject({
    account: { display_name: '模拟作者', version: 2 },
  })
})

it('立即取消会中止请求，未配置的地址返回本地错误', async () => {
  const mock = createMockFetch('success')
  const controller = new AbortController()
  const pending = mock(session, { signal: controller.signal })
  controller.abort()
  await expect(pending).rejects.toMatchObject({ name: 'AbortError' })
  expect((await mock('/api/v1/unknown')).status).toBe(404)
})
