// @vitest-environment node
import { expect, expectTypeOf, it, vi } from 'vitest'
import { ApiError, createApiClient } from './client'
import type { components } from './generated/schema'

const me = '/accounts/me'
const edit = { expected_version: 1, display_name: '研究员' }
const csrf = '/api/v1/sessions/csrf'
const account = {
  account_id: crypto.randomUUID(),
  login_name: 'reader',
  roles: ['researcher'],
} satisfies components['schemas']['Account']
const profile = {
  account: { ...account, display_name: '研究员', enabled: true, version: 1 },
} satisfies Pick<components['schemas']['AccountResult'], 'account'>
const searchPage = {
  items: [],
  total: 0,
  page: 1,
  page_size: 20,
  has_next: false,
  entity_type: 'achievement',
  facets: { type: [], year: [], institution_id: [], domain_id: [] },
  snapshot_token: crypto.randomUUID(),
  index_version: 'v1',
  visibility_changed: false,
  updated_at: '2026-12-01T00:00:00Z',
} satisfies Omit<components['schemas']['SearchPage'], 'request_id' | 'schema_version'>
const uuid = /^[a-f\d]{8}-(?:[a-f\d]{4}-){3}[a-f\d]{12}$/

function reply(init: RequestInit | undefined, data: object = {}, status = 200, extra = {}) {
  const id = new Headers(init?.headers).get('X-Request-Id')
  if (!id) throw new Error('缺少请求编号')
  const headers = {
    'X-Request-Id': id,
    'X-Schema-Version': '1.0',
    'Cache-Control': 'no-store',
    ...extra,
  }
  if (status === 204) return new Response(null, { status, headers })
  if (data instanceof Blob) return new Response(data, { headers })
  return Response.json({ request_id: id, schema_version: '1.0', ...data }, { status, headers })
}

function stub(handle: typeof fetch, onSessionExpired?: () => void) {
  const transport = vi.fn<typeof fetch>(async (url, init) => {
    if (url === csrf) return reply(init, { csrf_token: 'csrf-' + crypto.randomUUID() })
    return handle(url, init)
  })
  return {
    api: createApiClient({
      fetch: transport,
      ...(onSessionExpired ? { onSessionExpired } : {}),
    }),
    transport,
  }
}

it.each([
  ['缺少 account', {}],
  ['缺少嵌套必填项', { account }],
  ['资料为空', { account: null }],
  ['角色枚举错误', { account: { ...profile.account, roles: ['unknown'] } }],
  ['启用状态类型错误', { account: { ...profile.account, enabled: 'true' } }],
  ['版本不合法', { account: { ...profile.account, version: 0 } }],
  ['包含未声明属性', { account: { ...profile.account, private_note: '内部信息' } }],
] as const)('GET /accounts/me 即使编号和结构版本正确也拒绝异常响应（%s）', async (_, data) => {
  const { api } = stub(async (_, init) => reply(init, data))
  await expect(api.get(me)).rejects.toMatchObject({
    code: 'INVALID_RESPONSE',
    status: 200,
    requestId: expect.stringMatching(uuid),
  })
})

it('按具体操作检查成功状态码和响应结构', async () => {
  const { api, transport } = stub(async (_, init) => reply(init, profile))
  transport.mockImplementationOnce(async (_, init) => reply(init, profile, 201))
  await expect(api.get(me)).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  await expect(api.get('/search')).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  await expect(api.get(me)).resolves.toMatchObject({ data: profile })
})

it('查询只发往同源路径，多选条件重复传入，中文和保留字符只编码一次', async () => {
  const { api, transport } = stub(async (_, init) => reply(init, searchPage))
  await api.get('/search', { query: { q: '检索 &+?', type: ['paper', 'project'] } })
  const [url, init] = transport.mock.calls[0]!
  expect(url).toBe('/api/v1/search?q=%E6%A3%80%E7%B4%A2+%26%2B%3F&type=paper&type=project')
  expect(init).toMatchObject({
    mode: 'same-origin',
    credentials: 'same-origin',
    method: 'GET',
    cache: 'no-store',
    redirect: 'error',
  })
  const headers = new Headers(init?.headers)
  expect(headers.get('X-Request-Id')).toMatch(uuid)
  expect(headers.get('X-Schema-Version')).toBe('1.0')
  for (const name of ['Cookie', 'X-CSRF-Token', 'Idempotency-Key'])
    expect(headers.has(name)).toBe(false)
  expect(() =>
    api.get('/achievements/{achievement_id}', { path: { achievement_id: '../admin' } }),
  ).toThrow()
  expect(transport).toHaveBeenCalledTimes(1)
})

it('双击只提交一次；断网后显式重试保留正文和键，新操作更换键，每次传输单独编号', async () => {
  let lost = true
  const { api, transport } = stub(async (_, init) => {
    if (lost) {
      lost = false
      throw new TypeError('网络中断')
    }
    return reply(init, profile)
  })
  const draft = { ...edit }
  const action = api.prepare('patch', me, { body: draft })
  const first = action.send()
  expect(action.send()).toBe(first)
  await expect(first).rejects.toMatchObject({ code: 'NETWORK_ERROR' })
  draft.display_name = '修改后'
  await action.send()
  await api.prepare('patch', me, { body: draft }).send()
  expect(transport.mock.calls.map(([url]) => url)).toEqual([
    csrf,
    '/api/v1/accounts/me',
    '/api/v1/accounts/me',
    '/api/v1/accounts/me',
  ])
  const headers = transport.mock.calls.map(([, init]) => new Headers(init?.headers))
  expect(new Set(headers.map((h) => h.get('X-Request-Id'))).size).toBe(4)
  const [initial, retry, next] = headers.slice(1)
  const key = initial!.get('Idempotency-Key')
  expect(key).toMatch(uuid)
  expect(retry!.get('Idempotency-Key')).toBe(key)
  expect(next!.get('Idempotency-Key')).not.toBe(key)
  expect(initial!.get('X-CSRF-Token')).toMatch(/^csrf-/)
  expect(initial!.get('Content-Type')).toBe('application/json')
  expect(transport.mock.calls.slice(1).map(([, init]) => init?.body)).toEqual(
    [edit, edit, draft].map((body) => JSON.stringify(body)),
  )
})

it('注册、登录、改密和两种退出都更新防伪值，只有注册和改密带请求键', async () => {
  const { api, transport } = stub(async (_, init) => {
    if (init?.method === 'DELETE') return reply(init, {}, 204)
    if (init?.method === 'POST')
      return reply(init, { account, expires_at: '2026-12-31T12:00:00Z' }, 201, {
        Location: '/api/v1/sessions/current',
      })
    return reply(init, { account_id: account.account_id, version: 2 })
  })
  const credentials = { login_name: 'reader', password: '示例输入' }
  await api.prepare('post', '/registrations', { body: credentials }).send()
  await api.prepare('post', '/sessions', { body: credentials }).send()
  await api
    .prepare('put', '/accounts/me/password', {
      body: { expected_version: 1, current_password: '原输入', new_password: '新输入' },
    })
    .send()
  const result = await api.prepare('delete', '/sessions/current', {}).send()
  expect(result.data).toBeUndefined()
  expectTypeOf(result.data).toEqualTypeOf<undefined>()
  await api.prepare('delete', '/sessions', {}).send()
  const calls = transport.mock.calls
  expect(calls.filter(([url]) => url === csrf)).toHaveLength(5)
  const writes = calls.filter(([url]) => url !== csrf).map(([, init]) => new Headers(init?.headers))
  expect(writes.map((h) => h.has('Idempotency-Key'))).toEqual([true, false, true, false, false])
  expect(new Set(writes.map((h) => h.get('X-CSRF-Token'))).size).toBe(5)
})

it.each([
  ['登录名已被使用', '登录名已使用，请登录或更换登录名。'],
  ['注册已完成，请检查当前会话或使用原账号登录', '请先检查当前会话'],
  ['请求正在办理，请稍后查询', '请先检查当前会话'],
  ['同一请求键对应的内容不一致', '请先检查当前会话'],
  ['未知冲突，包含未审核的服务端文本', '请先检查当前会话'],
])('T-31 注册冲突仅在确认重名时提示更换登录名：%s', async (message, expected) => {
  const { api, transport } = stub(async (_, init) =>
    reply(init, { code: 'CONFLICT', message }, 409),
  )
  const body = { login_name: 'reader', password: '示例输入' }
  const action = api.prepare('post', '/registrations', { body })
  const result = action.send()
  await expect(result).rejects.toMatchObject({
    status: 409,
    code: 'CONFLICT',
    message: expect.stringContaining(expected),
    loginNameTaken: message === '登录名已被使用',
  })
  await expect(result).rejects.not.toHaveProperty('message', expect.stringContaining(message))
  expect(action.send()).toBe(result)
  expect(transport).toHaveBeenCalledTimes(2)
})

it('取消等待防伪值的写入时，另一项仍可完成', async () => {
  let release!: () => void
  const gate = new Promise<void>((resolve) => {
    release = resolve
  })
  const transport = vi.fn<typeof fetch>(async (url, init) => {
    await gate
    return reply(init, url === csrf ? { csrf_token: crypto.randomUUID() } : profile)
  })
  const api = createApiClient({ fetch: transport })
  const abort = new AbortController()
  const first = api.prepare('patch', me, { body: edit }).send(abort.signal)
  const second = api.prepare('patch', me, { body: { ...edit, display_name: '乙' } }).send()
  abort.abort()
  await expect(first).rejects.toMatchObject({ name: 'AbortError' })
  release()
  await second
  expect(transport).toHaveBeenCalledTimes(2)
  expect(transport.mock.calls[1]?.[1]?.body).toContain('乙')
})

it('调用前取消不发请求，读取响应期间取消不弹错误提示', async () => {
  const abort = new AbortController()
  const { api, transport } = stub(async (_, init) => {
    const response = reply(init)
    vi.spyOn(response, 'json').mockImplementation(async () => {
      abort.abort()
      throw abort.signal.reason
    })
    return response
  })
  await expect(api.get('/search', { signal: AbortSignal.abort() })).rejects.toMatchObject({
    name: 'AbortError',
  })
  expect(transport).not.toHaveBeenCalled()
  await expect(api.get(me, { signal: abort.signal })).rejects.toMatchObject({ name: 'AbortError' })
  expect(transport.mock.calls[0]?.[1]?.signal).toBe(abort.signal)
})

it('登录错误与过期分开处理，迟到的 401 不能注销新账号', async () => {
  const onSessionExpired = vi.fn()
  let account = 'a'
  const { transport } = stub(async (_, init) =>
    reply(init, { code: 'UNAUTHENTICATED', message: '请登录' }, 401, {
      'WWW-Authenticate': 'Session realm="ScholarFlow"',
    }),
  )
  const api = createApiClient({ fetch: transport, readSession: () => account, onSessionExpired })
  const login = api.prepare('post', '/sessions', {
    body: { login_name: 'a', password: '输入错误' },
  })
  await expect(login.send()).rejects.toThrow('登录名或密码错误')
  const late = api.get(me)
  const previous = api.prepare('patch', me, { body: edit })
  account = 'b'
  await expect(late).rejects.toMatchObject({ name: 'AbortError' })
  await expect(previous.send()).rejects.toMatchObject({ name: 'AbortError' })
  expect(onSessionExpired).not.toHaveBeenCalled()
  await expect(api.get(me)).rejects.toMatchObject({ status: 401, code: 'UNAUTHENTICATED' })
  expect(onSessionExpired).toHaveBeenCalledTimes(1)
  await expect(api.prepare('delete', '/sessions', {}).send()).rejects.toThrow('登录已失效')
})

it.each(['缺少认证头', '请求编号不符'])(
  '401 响应%s时不清除当前会话或中断其他操作',
  async (cause) => {
    const onSessionExpired = vi.fn()
    const { transport } = stub(async (_, init) => reply(init, profile))
    const api = createApiClient({ fetch: transport, onSessionExpired })
    const prepared = api.prepare('patch', me, { body: edit })
    transport.mockImplementationOnce(async (_, init) =>
      reply(
        init,
        { code: 'UNAUTHENTICATED', message: '请登录' },
        401,
        cause === '缺少认证头'
          ? {}
          : {
              'WWW-Authenticate': 'Session realm="ScholarFlow"',
              'X-Request-Id': crypto.randomUUID(),
            },
      ),
    )
    await expect(api.get(me)).rejects.toMatchObject({ status: 401, code: 'INVALID_RESPONSE' })
    expect(onSessionExpired).not.toHaveBeenCalled()
    await expect(prepared.send()).resolves.toMatchObject({ data: profile })
  },
)

it('换账号后不能复用已完成的提交结果', async () => {
  let account = 'a'
  const { transport } = stub(async (_, init) => reply(init, profile))
  const api = createApiClient({ fetch: transport, readSession: () => account })
  const action = api.prepare('patch', me, { body: edit })
  await action.send()
  account = 'b'
  await expect(action.send()).rejects.toMatchObject({ name: 'AbortError' })
  expect(transport).toHaveBeenCalledTimes(2)
})

it('登录收到 201 后遇到非法正文，下次提交仍要更新防伪值', async () => {
  const { api, transport } = stub(async (_, init) => {
    if (init?.method !== 'POST') return reply(init, profile)
    const headers = reply(init, {}, 201, { Location: '/api/v1/sessions/current' }).headers
    return new Response('{', { status: 201, headers })
  })
  const login = api.prepare('post', '/sessions', {
    body: { login_name: 'a', password: '模拟输入' },
  })
  await expect(login.send()).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  await api.prepare('patch', me, { body: edit }).send()
  expect(transport.mock.calls.filter(([url]) => url === csrf)).toHaveLength(2)
})

it('防伪值缺失或返回 403 时禁止自动重放，下次操作重新获取', async () => {
  const { api, transport } = stub(async (_, init) =>
    reply(init, { code: 'FORBIDDEN', message: '禁止' }, 403),
  )
  transport.mockImplementationOnce(async (_, init) => reply(init, { csrf_token: '' }))
  const save = () => api.prepare('patch', me, { body: edit }).send()
  await expect(save()).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  await expect(save()).rejects.toMatchObject({ status: 403 })
  await expect(save()).rejects.toMatchObject({ status: 403 })
  expect(transport.mock.calls.filter(([url]) => url === csrf)).toHaveLength(3)
  expect(transport).toHaveBeenCalledTimes(5)
})

it('注册响应丢失时提示先查当前会话，重复点击不会再提交密码', async () => {
  const { api, transport } = stub(async () => {
    throw new TypeError('内部信息')
  })
  const action = api.prepare('post', '/registrations', {
    body: { login_name: 'reader', password: '示例输入' },
  })
  await expect(action.send()).rejects.toThrow('先查询当前会话')
  await expect(action.send()).rejects.toThrow('原登录名')
  expect(transport).toHaveBeenCalledTimes(2)
})

it('文件上传交由浏览器补充分隔符，下载返回 Blob 并保留文件名', async () => {
  const file = new Blob(['示例'], { type: 'application/pdf' })
  const { api, transport } = stub(async (_, init) =>
    init?.method === 'POST'
      ? reply(
          init,
          {
            attachment_id: crypto.randomUUID(),
            application_id: crypto.randomUUID(),
            media_type: file.type,
            size_bytes: file.size,
          },
          201,
          { Location: '/api/v1/claims/a/attachments/b' },
        )
      : reply(init, file, 200, { 'Content-Disposition': 'attachment; filename="sample.pdf"' }),
  )
  const created = await api
    .prepare('post', '/claims/{application_id}/attachments', {
      path: { application_id: 'a' },
      body: { file },
    })
    .send()
  expect(created.location).toBe('/api/v1/claims/a/attachments/b')
  const init = transport.mock.calls[1]?.[1]
  expect(new Headers(init?.headers).has('Content-Type')).toBe(false)
  expect(init?.body).toBeInstanceOf(FormData)
  expect((init?.body as FormData).get('file')).toBeInstanceOf(Blob)
  const { data, contentDisposition } = await api.get(
    '/claims/{application_id}/attachments/{attachment_id}',
    {
      path: { application_id: 'a', attachment_id: 'b' },
    },
  )
  expectTypeOf(data).toEqualTypeOf<Blob>()
  expect(await data.text()).toBe('示例')
  expect(contentDisposition).toContain('sample.pdf')
})

const correction = {
  target_type: 'scholar',
  target_id: crypto.randomUUID(),
  issue_type: 'other',
  expected_version: 1,
  reason: '同名',
  evidence_url: 'https://example.invalid',
} satisfies components['schemas']['SubmitCorrection']

it.each([undefined, 5, 15, 513])(
  '回执凭据长度为 %s 时提示核实结果，重复点击不再写入',
  async (length) => {
    const receipt_no = crypto.randomUUID()
    const { api, transport } = stub(async (_, init) =>
      reply(init, { receipt_no, state: 'submitted' }, 201, {
        Location: '/api/v1/receipts/' + receipt_no,
        ...(length === undefined ? {} : { 'Receipt-Token': 'a'.repeat(length) }),
      }),
    )
    const action = api.prepare('post', '/corrections', { body: correction })
    const response = action.send()
    await expect(response).rejects.toMatchObject({
      code: 'INVALID_RESPONSE',
      status: 201,
      requestId: expect.stringMatching(uuid),
      message: expect.stringMatching(/请求编号 .*核实结果，避免重复提交/),
    })
    expect(action.send()).toBe(response)
    expect(transport).toHaveBeenCalledTimes(2)
  },
)

it.each([16, 512])('长度为 %i 的回执凭据只发到对应的查询请求头', async (length) => {
  const receiptToken = 'a'.repeat(length)
  const receipt = { receipt_no: crypto.randomUUID(), state: 'submitted' }
  const { api, transport } = stub(async (url, init) => {
    if (init?.method === 'POST')
      return reply(init, receipt, 201, {
        Location: '/api/v1/receipts/' + receipt.receipt_no,
        'Receipt-Token': receiptToken,
      })
    return reply(init, url === '/api/v1/search' ? searchPage : receipt)
  })
  const result = await api.prepare('post', '/corrections', { body: correction }).send()
  expectTypeOf(result.data).toEqualTypeOf<components['schemas']['CorrectionReceipt']>()
  expect(result.receiptToken).toBe(receiptToken)
  await api.get('/receipts/{receipt_no}', {
    path: { receipt_no: result.data.receipt_no },
    receiptToken,
  })
  await api.get('/search')
  expect(transport.mock.calls[2]?.[0]).toBe('/api/v1/receipts/' + receipt.receipt_no)
  expect(
    transport.mock.calls.map(([, init]) => new Headers(init?.headers).get('Receipt-Token')),
  ).toEqual([null, null, receiptToken, null])
})

it.each([undefined, '', 'not a uri'])(
  '纠错成功响应拒绝缺失或无效的 Location（%s）',
  async (location) => {
    const { api } = stub(async (_, init) =>
      reply(init, { receipt_no: crypto.randomUUID(), state: 'submitted' }, 201, {
        'Receipt-Token': crypto.randomUUID(),
        ...(location === undefined ? {} : { Location: location }),
      }),
    )
    await expect(
      api.prepare('post', '/corrections', { body: correction }).send(),
    ).rejects.toMatchObject({
      code: 'INVALID_RESPONSE',
      status: 201,
    })
  },
)

it('文件响应缺少 Content-Disposition 时拒绝下载', async () => {
  const { api } = stub(async (_, init) => reply(init, new Blob(['示例'], { type: 'image/png' })))
  await expect(
    api.get('/claims/{application_id}/attachments/{attachment_id}', {
      path: { application_id: 'a', attachment_id: 'b' },
    }),
  ).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
})

it.each([undefined, '0', '-1', '2.5', '9007199254740992'])(
  '限流响应拒绝无效的 Retry-After（%s）',
  async (seconds) => {
    const { api } = stub(async (_, init) =>
      reply(
        init,
        { code: 'RATE_LIMITED', message: '请等待' },
        429,
        seconds === undefined ? {} : { 'Retry-After': seconds },
      ),
    )
    await expect(api.get(me)).rejects.toMatchObject({ code: 'INVALID_RESPONSE', status: 429 })
  },
)

it('已受理任务需要返回地址和正整数等待时间', async () => {
  const task_id = crypto.randomUUID()
  const location = '/api/v1/collection-tasks/' + task_id
  const receipt = {
    task_id,
    state: 'running',
    version: 2,
    retry_count: 0,
    stop_requested: true,
    updated_at: '2026-12-01T00:00:00Z',
  }
  const { api, transport } = stub(async (_, init) =>
    reply(init, receipt, 202, { Location: location, 'Retry-After': '1' }),
  )
  const stop = () =>
    api
      .prepare('post', '/collection-tasks/{task_id}/stop-requests', {
        path: { task_id },
        body: { expected_version: 1 },
      })
      .send()
  transport.mockImplementationOnce(async (_, init) =>
    reply(init, receipt, 202, { Location: location }),
  )
  await expect(stop()).rejects.toMatchObject({ status: 202, code: 'INVALID_RESPONSE' })
  await expect(stop()).resolves.toMatchObject({ location, retryAfter: 1 })
})

it('校验禁止缓存指令和身份验证提示，忽略普通读取响应中的回执凭据', async () => {
  const { api, transport } = stub(async (_, init) =>
    reply(init, profile, 200, { 'Receipt-Token': crypto.randomUUID() }),
  )
  transport.mockImplementationOnce(async (_, init) =>
    reply(init, profile, 200, { 'Cache-Control': 'public' }),
  )
  transport.mockImplementationOnce(async (_, init) =>
    reply(init, { code: 'UNAUTHENTICATED', message: '请登录' }, 401),
  )
  await expect(api.get(me)).rejects.toMatchObject({ code: 'INVALID_RESPONSE', status: 200 })
  await expect(api.get(me)).rejects.toMatchObject({ code: 'INVALID_RESPONSE', status: 401 })
  await expect(api.get(me)).resolves.toMatchObject({ receiptToken: null })
})

it('改密的 401 留给页面区分原密码错误，不触发通用会话过期处理', async () => {
  const onSessionExpired = vi.fn()
  const { api } = stub(
    async (_, init) =>
      reply(init, { code: 'UNAUTHENTICATED', message: '原密码不正确' }, 401, {
        'WWW-Authenticate': 'Session realm="ScholarFlow"',
      }),
    onSessionExpired,
  )
  await expect(
    api
      .prepare('put', '/accounts/me/password', {
        body: {
          expected_version: 1,
          current_password: 'wrong-password',
          new_password: 'long-new-password',
        },
      })
      .send(),
  ).rejects.toMatchObject({ status: 401, code: 'UNAUTHENTICATED' })
  expect(onSessionExpired).not.toHaveBeenCalled()
})

it('错误只给出安全提示和必要的校验信息，限流读取 Retry-After', async () => {
  const details = [{ name: 'q', reason: '输入过长' }]
  const { api } = stub(async (url, init) =>
    url === '/api/v1/search'
      ? reply(init, { code: 'INVALID_INPUT', message: '内部信息', details }, 400)
      : reply(init, { code: 'RATE_LIMITED', message: '内部信息' }, 429, { 'Retry-After': '30' }),
  )
  await expect(api.get('/search')).rejects.toMatchObject({
    status: 400,
    message: '请检查输入内容后再提交。',
    details,
  })
  await expect(api.get(me)).rejects.toMatchObject({
    status: 429,
    message: expect.stringContaining('30 秒'),
    retryAfter: 30,
  })
})

it('不能把代理错误页、响应编号不符和未知版本当作业务结果', async () => {
  const { api, transport } = stub(
    async () => new Response('<html>内部信息</html>', { status: 503 }),
  )
  transport.mockImplementationOnce(async (_, init) => reply(init, { request_id: 'wrong' }))
  transport.mockImplementationOnce(async (_, init) => reply(init, { schema_version: '2.0' }))
  await expect(api.get(me)).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  await expect(api.get(me)).rejects.toBeInstanceOf(ApiError)
  await expect(api.get(me)).rejects.toMatchObject({
    status: 503,
    code: 'SERVICE_UNAVAILABLE',
    message: expect.not.stringContaining('内部信息'),
  })
})

it('拒绝错误正文中的非法版本或错误码，保留传输编号', async () => {
  const { api, transport } = stub(async (_, init) =>
    reply(init, { code: 'CONFLICT', message: '冲突', current_version: -1 }, 409),
  )
  transport.mockImplementationOnce(async (_, init) =>
    reply(init, { code: 'NETWORK_ERROR', message: '内部信息' }, 400),
  )
  for (const status of [400, 409]) {
    await expect(api.get(me)).rejects.toMatchObject({
      status,
      code: 'INVALID_RESPONSE',
      requestId: expect.stringMatching(uuid),
    })
  }
})
