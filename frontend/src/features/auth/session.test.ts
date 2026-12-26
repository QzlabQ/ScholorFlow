import { onTestFinished, expect, it, vi } from 'vitest'
import { createApiClient } from '@/api/client'
import { createMockFetch } from '@/api/mock'
import { createSession } from './session'

const login = { login_name: 'researcher01', password: crypto.randomUUID() }
const current = '/api/v1/sessions/current'

function errorResponse(init?: RequestInit) {
  const id = new Headers(init?.headers).get('X-Request-Id')!
  return Response.json(
    { request_id: id, schema_version: '1.0', code: 'UNAUTHENTICATED', message: '会话过期' },
    {
      status: 401,
      headers: {
        'X-Request-Id': id,
        'X-Schema-Version': '1.0',
        'Cache-Control': 'no-store',
        'WWW-Authenticate': 'Session realm="ScholarFlow"',
      },
    },
  )
}

function setup(handle: typeof fetch) {
  const transport = vi.fn(handle)
  const auth = createSession((options) => createApiClient({ ...options, fetch: transport }))
  const refresh = () => auth.cache.fetchQuery(auth.query)
  const read = () => auth.cache.getQueryData(auth.query.queryKey)
  onTestFinished(() => auth.cache.clear())
  return { ...auth, transport, refresh, read }
}

it.each(['success', 'expired', 'unavailable'] as const)(
  '注册响应丢失只核实会话，不重发密码（%s）',
  async (scenario) => {
    const mock = createMockFetch(scenario)
    const { authenticate, transport, read } = setup(async (url, init) => {
      if (url === '/api/v1/registrations') throw new TypeError('连接中断')
      return mock(url, init)
    })
    const request = authenticate('register', login)
    if (scenario === 'success') {
      await request
      expect(read()).toMatchObject({ session: { account: { login_name: login.login_name } } })
    } else {
      await expect(request).rejects.toThrow(
        scenario === 'expired' ? /原登录名和密码登录/ : /刷新页面核实/,
      )
    }
    expect(transport.mock.calls.map(([url]) => url)).toEqual([
      '/api/v1/sessions/csrf',
      '/api/v1/registrations',
      current,
    ])
  },
)

it.each([502, 504])('T-31 注册遇到网关 %i 时只查询会话，不重发注册', async (status) => {
  const mock = createMockFetch('success')
  const { authenticate, transport, read } = setup(async (url, init) => {
    if (url === '/api/v1/registrations') return new Response('网关错误', { status })
    return mock(url, init)
  })
  await authenticate('register', login)
  expect(read()).toMatchObject({ session: { account: { login_name: login.login_name } } })
  expect(transport.mock.calls.map(([url]) => url)).toEqual([
    '/api/v1/sessions/csrf',
    '/api/v1/registrations',
    current,
  ])
})

it('T-31 注册响应丢失，其他窗口切换的账号不能作为本次注册结果', async () => {
  const mock = createMockFetch('success')
  const { authenticate, read } = setup(async (url, init) => {
    if (url === '/api/v1/registrations') throw new TypeError('连接中断')
    return mock(url, init)
  })
  await expect(authenticate('register', { ...login, login_name: 'reader02' })).rejects.toThrow(
    /核对登录账号/,
  )
  expect(read()).toBeUndefined()
})

it('注册前获取防伪值失败时不误报注册已提交', async () => {
  const { authenticate, transport } = setup(async () => {
    throw new TypeError('连接中断')
  })
  await expect(authenticate('register', login)).rejects.toThrow(/网络连接中断/)
  expect(transport).toHaveBeenCalledTimes(1)
})

it('重新核实同一会话保留查询，切换账号清除回执、草稿并拒绝旧提交', async () => {
  const mock = createMockFetch('success')
  let switched = false
  const other = crypto.randomUUID()
  const { cache, api, refresh } = setup(async (url, init) => {
    const result = await mock(url, init)
    if (!switched) return result
    const body = await result.json()
    body.account.account_id = other
    body.account.login_name = 'reader02'
    return Response.json(body, { headers: result.headers })
  })
  await refresh()
  const previous = api.prepare('patch', '/accounts/me', {
    body: { expected_version: 1, display_name: '甲' },
  })
  cache.setQueryData(['draft'], 1)
  cache.setQueryData(['receipts'], 2)
  await refresh()
  expect(cache.getQueryData(['draft'])).toBe(1)
  switched = true
  expect((await refresh()).session?.account.account_id).toBe(other)
  expect(cache.getQueryData(['draft'])).toBeUndefined()
  expect(cache.getQueryData(['receipts'])).toBeUndefined()
  await expect(previous.send()).rejects.toMatchObject({ name: 'AbortError' })
})

it('T-33 重新核实账号期间退出操作不能中止核实或向另一账号发送请求', async () => {
  const mock = createMockFetch('success')
  const { refresh, logout, transport } = setup(mock)
  await refresh()
  let resume!: () => void
  transport.mockImplementationOnce(async (url, init) => {
    await new Promise<void>((resolve) => {
      resume = resolve
    })
    return mock(url, init)
  })
  const checking = refresh()
  await expect(logout(true)).rejects.toThrow(/核实登录状态/)
  resume()
  expect((await checking).session?.account.login_name).toBe(login.login_name)
  expect(transport.mock.calls.map(([url]) => url)).toEqual([current, current])
})

it('受保护请求返回 401 时清除当前会话及私人查询', async () => {
  const mock = createMockFetch('success')
  const { cache, api, refresh, read } = setup(async (url, init) =>
    url === current ? mock(url, init) : errorResponse(init),
  )
  await refresh()
  cache.setQueryData(['draft'], 1)
  await expect(api.get('/accounts/me')).rejects.toMatchObject({ status: 401 })
  expect(read()).toEqual({ session: null, expired: true })
  expect(cache.getQueryData(['draft'])).toBeUndefined()
})

it('退出失败保留原身份，重试成功清除缓存', async () => {
  const mock = createMockFetch('success')
  let fail = true
  const { cache, refresh, logout, read } = setup(async (url, init) => {
    if (init?.method !== 'DELETE') return mock(url, init)
    if (fail) throw new Error()
    return new Response(null, {
      status: 204,
      headers: {
        'X-Request-Id': new Headers(init.headers).get('X-Request-Id')!,
        'X-Schema-Version': '1.0',
        'Cache-Control': 'no-store',
      },
    })
  })
  const initial = await refresh()
  cache.setQueryData(['draft'], 1)
  await expect(logout(false)).rejects.toMatchObject({ code: 'NETWORK_ERROR' })
  expect(read()).toEqual(initial)
  fail = false
  await logout(false)
  expect(read()).toEqual({ session: null, expired: false })
  expect(cache.getQueryData(['draft'])).toBeUndefined()
})
