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

async function issuedSession(mock: typeof fetch, init?: RequestInit) {
  const response = await mock(current, { headers: new Headers(init?.headers) })
  const body = await response.json()
  // 签发时的时间精度可能高于数据库，门户授权需查询当前会话。
  body.expires_at = body.expires_at.replace('Z', '123456Z')
  response.headers.set('Location', current)
  return Response.json(body, { status: 201, headers: response.headers })
}

it.each(['login', 'register'] as const)(
  'T-32 %s 后按当前会话恢复权限，首次回焦不会清空同一会话的草稿',
  async (mode) => {
    const mock = createMockFetch('success')
    const portal = crypto.randomUUID()
    const { authenticate, cache, read, refresh } = setup(async (url, init) => {
      if (init?.method === 'POST') return issuedSession(mock, init)
      const response = await mock(url, init)
      if (url !== current || mode !== 'login') return response
      const body = await response.json()
      body.account.managed_portal_id = portal
      return Response.json(body, { headers: response.headers })
    })
    await authenticate(mode, login)
    if (mode === 'login')
      expect(read()).toMatchObject({ session: { account: { managed_portal_id: portal } } })
    cache.setQueryData(['draft'], 1)
    await refresh()
    expect(cache.getQueryData(['draft'])).toBe(1)
  },
)

it('T-30 登录签发后另一窗口切换账号，不进入其他账号的工作区', async () => {
  const mock = createMockFetch('success')
  const { authenticate, read } = setup(async (url, init) => {
    if (init?.method === 'POST') return issuedSession(mock, init)
    const response = await mock(url, init)
    if (url !== current) return response
    const body = await response.json()
    body.account.account_id = crypto.randomUUID()
    body.account.login_name = 'reader02'
    return Response.json(body, { headers: response.headers })
  })
  await expect(authenticate('login', login)).rejects.toThrow(/核对登录账号/)
  expect(read()).toBeUndefined()
})

it('核实身份遇到不合规的 401 时提示重试，保留待核实的会话与草稿', async () => {
  const { refresh, read, cache, transport } = setup(createMockFetch('success'))
  const initial = await refresh()
  cache.setQueryData(['draft'], 1)
  transport.mockImplementationOnce(async (_, init) => {
    const response = errorResponse(init)
    response.headers.delete('WWW-Authenticate')
    return response
  })
  await expect(refresh()).rejects.toMatchObject({ status: 401, code: 'INVALID_RESPONSE' })
  expect(read()).toEqual(initial)
  expect(cache.getQueryData(['draft'])).toBe(1)
})

it('T-31 注册结果不明且查询会话的请求编号不符时，不能断定未登录', async () => {
  const mock = createMockFetch('success')
  const { authenticate } = setup(async (url, init) => {
    if (url === '/api/v1/registrations') throw new TypeError('连接中断')
    if (url !== current) return mock(url, init)
    const response = errorResponse(init)
    response.headers.set('X-Request-Id', crypto.randomUUID())
    return response
  })
  await expect(authenticate('register', login)).rejects.toThrow(/刷新页面核实/)
})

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

it('已确认的访客登录、同账号重登及门户授权变化都要清除旧页面', async () => {
  const member = createMockFetch('success')
  const { refresh, transport } = setup(member)
  transport.mockImplementationOnce(createMockFetch('expired'))
  expect((await refresh()).generation).toBe(0)
  expect((await refresh()).generation).toBe(1)
  expect((await refresh()).generation).toBe(1)
  const expires_at = new Date(Date.now() + 60_000).toISOString()
  transport.mockImplementationOnce(async (url, init) => {
    const response = await member(url, init)
    return Response.json({ ...(await response.json()), expires_at }, { headers: response.headers })
  })
  expect((await refresh()).generation).toBe(2)
  transport.mockImplementationOnce(async (url, init) => {
    const response = await member(url, init)
    const body = await response.json()
    body.account.managed_portal_id = crypto.randomUUID()
    return Response.json({ ...body, expires_at }, { headers: response.headers })
  })
  expect((await refresh()).generation).toBe(3)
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

it('回焦时已确认同一账号，迟到的操作前核验不能覆盖新结果或放行旧提交', async () => {
  const { refresh, read, verify, transport } = setup(createMockFetch('success'))
  const initial = await refresh()
  let resume!: () => void
  transport.mockImplementationOnce(async (_, init) => {
    await new Promise<void>((resolve) => {
      resume = resolve
    })
    return errorResponse(init)
  })
  const checking = verify(initial.session)
  const latest = await refresh()
  resume()
  await expect(checking).resolves.toBe(false)
  expect(read()).toEqual(latest)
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
  expect(read()).toEqual({ session: null, expired: true, generation: 1 })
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
  expect(read()).toEqual({ session: null, expired: false, generation: 1 })
  expect(cache.getQueryData(['draft'])).toBeUndefined()
})
