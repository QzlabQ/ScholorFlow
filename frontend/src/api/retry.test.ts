// @vitest-environment node
import { expect, it, vi } from 'vitest'
import { createApiClient } from './client'
import { createMockFetch } from './mock'

const body = { expected_version: 1, display_name: '研究员甲' }

it.each(['登录', '注册', '退出'])('%s前获取防伪值失败可用同一提交显式重试', async (kind) => {
  const mock = createMockFetch('success')
  const csrf = '/api/v1/sessions/csrf'
  const transport = vi.fn<typeof fetch>(async (url, init) => {
    if (url === csrf) return mock(url, init)
    const location = '/api/v1/sessions/current'
    const session = await mock(location, { headers: new Headers(init?.headers) })
    const headers = session.headers
    if (init?.method === 'DELETE') {
      headers.delete('Content-Type')
      return new Response(null, { status: 204, headers })
    }
    headers.set('Location', location)
    return new Response(session.body, { status: 201, headers })
  })
  transport
    .mockRejectedValueOnce(new TypeError('断网'))
    .mockImplementationOnce(async (url, init) => {
      const { headers } = await mock(url, init)
      return Response.json({}, { headers })
    })
  const api = createApiClient({ fetch: transport })
  const action =
    kind === '退出'
      ? api.prepare('delete', '/sessions/current', {})
      : api.prepare('post', kind === '登录' ? '/sessions' : '/registrations', {
          body: { login_name: 'reader', password: '模拟输入' },
        })
  await expect(action.send()).rejects.toMatchObject({ code: 'NETWORK_ERROR' })
  await expect(action.send()).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  expect(transport.mock.calls.map(([url]) => url)).toEqual([csrf, csrf])
  const retry = action.send()
  expect(action.send()).toBe(retry)
  await expect(retry).resolves.toMatchObject({ status: kind === '退出' ? 204 : 201 })
  expect(transport.mock.calls.map(([, init]) => init?.method)).toEqual([
    'GET',
    'GET',
    'GET',
    kind === '退出' ? 'DELETE' : 'POST',
  ])
})

it.each(['调用前', '等待防伪值时'])('%s取消可用新信号继续原提交', async (phase) => {
  const transport = vi.fn(createMockFetch('success'))
  const action = createApiClient({ fetch: transport }).prepare('patch', '/accounts/me', { body })
  const controller = new AbortController()
  if (phase === '调用前') controller.abort()
  const first = action.send(controller.signal)
  if (phase === '等待防伪值时') controller.abort('取消保存')
  await expect(first).rejects.toBe(controller.signal.reason)
  expect(transport).toHaveBeenCalledTimes(phase === '调用前' ? 0 : 1)

  const result = await action.send(new AbortController().signal)
  expect(result.data.account.version).toBe(2)
  expect(transport).toHaveBeenCalledTimes(2)
})

it('取消后立即重试时，前一次的失败不能清除新请求，完成后取消也不能重复提交', async () => {
  const transport = vi.fn(createMockFetch('success'))
  const action = createApiClient({ fetch: transport }).prepare('patch', '/accounts/me', { body })
  const first = new AbortController()
  const second = new AbortController()
  const cancelled = action.send(first.signal)
  first.abort()
  const retry = action.send(second.signal)
  await expect(cancelled).rejects.toMatchObject({ name: 'AbortError' })
  expect(retry).not.toBe(cancelled)
  expect(action.send()).toBe(retry)
  expect((await retry).data.account.version).toBe(2)
  second.abort()
  expect(action.send()).toBe(retry)
  expect(transport).toHaveBeenCalledTimes(2)
})

it('服务端已保存但响应被取消，显式重试沿用原键和正文，只更新请求编号', async () => {
  const mock = createMockFetch('success')
  const controller = new AbortController()
  const writes: RequestInit[] = []
  const api = createApiClient({
    fetch: async (url, init) => {
      const response = await mock(url, init)
      if (init?.method === 'PATCH') {
        writes.push(init)
        if (writes.length === 1) controller.abort()
      }
      return response
    },
  })
  const action = api.prepare('patch', '/accounts/me', { body })
  await expect(action.send(controller.signal)).rejects.toMatchObject({ name: 'AbortError' })
  expect(writes).toHaveLength(1)

  const retry = action.send(new AbortController().signal)
  expect(action.send()).toBe(retry)
  expect((await retry).data.account.version).toBe(2)
  expect(action.send()).toBe(retry)
  expect(writes).toHaveLength(2)
  expect(writes[1]?.body).toBe(writes[0]?.body)
  const first = new Headers(writes[0]?.headers)
  const second = new Headers(writes[1]?.headers)
  expect(second.get('Idempotency-Key')).toBe(first.get('Idempotency-Key'))
  expect(second.get('X-Request-Id')).not.toBe(first.get('X-Request-Id'))
})

it('注册仅在尚未发出时允许取消后重试，注册结果未知时不重复发送密码', async () => {
  const mock = createMockFetch('success')
  const controller = new AbortController()
  const transport = vi.fn<typeof fetch>(async (url, init) => {
    if (init?.method === 'POST') controller.abort()
    return mock(url, init)
  })
  const action = createApiClient({ fetch: transport }).prepare('post', '/registrations', {
    body: { login_name: 'reader', password: '模拟输入' },
  })
  await expect(action.send(AbortSignal.abort())).rejects.toMatchObject({ name: 'AbortError' })
  expect(transport).not.toHaveBeenCalled()
  await expect(action.send(controller.signal)).rejects.toMatchObject({ name: 'AbortError' })
  await expect(action.send(new AbortController().signal)).rejects.toMatchObject({
    name: 'AbortError',
  })
  expect(transport).toHaveBeenCalledTimes(2)
})
