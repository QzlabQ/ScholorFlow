import type { components } from './generated/schema'

export type MockScenario = 'success' | 'expired' | 'conflict' | 'unavailable'
type Schema = components['schemas']
type Payload = Schema['CsrfToken'] | Schema['Session'] | Schema['AccountResult'] | Schema['Problem']

const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/

function respond(status: number, body: Payload): Response {
  const headers = new Headers({
    'X-Request-Id': body.request_id,
    'X-Schema-Version': body.schema_version,
    'Cache-Control': 'no-store',
  })
  if (status === 401) headers.set('WWW-Authenticate', 'Session realm="ScholarFlow"')
  return Response.json(body, { status, headers })
}

function isProfileEdit(value: unknown): value is Schema['EditProfile'] {
  if (!value || typeof value !== 'object' || !('expected_version' in value)) return false
  const version = value.expected_version
  if (typeof version !== 'number' || !Number.isInteger(version) || version < 1) return false
  const fields = Object.entries(value).filter(([key]) => key !== 'expected_version')
  return (
    fields.length > 0 &&
    fields.every(([key, field]) => {
      if (field !== null && (typeof field !== 'string' || !field.trim())) return false
      if (key === 'display_name') return field === null || field.length <= 80
      if (key === 'institution_name') return field === null || field.length <= 200
      if (key === 'email')
        return field === null || (field.length <= 254 && /^[^\s@]+@[^\s@]+$/.test(field))
      return false
    })
  )
}

/** 仅供开发和测试注入。每个实例独立保存资料，未模拟的请求不会转发到网络。 */
export function createMockFetch(scenario: MockScenario): typeof fetch {
  const token = crypto.randomUUID()
  const receipts = new Map<
    string,
    { edit: Schema['EditProfile']; account: Schema['AccountProfile'] }
  >()
  const account: Schema['Account'] = {
    account_id: '00000000-0000-4000-8000-000000000001',
    login_name: 'researcher01',
    roles: ['researcher'],
  }
  const profile: Schema['AccountProfile'] = {
    ...account,
    display_name: '模拟研究员',
    enabled: true,
    version: scenario === 'conflict' ? 2 : 1,
  }
  const expiresAt = new Date(Date.now() + 7 * 24 * 60 * 60 * 1000).toISOString()

  return async (input, init) => {
    const target = input instanceof Request ? input : new URL(input, 'https://mock.example.invalid')
    const request = new Request(target, init)
    await Promise.resolve()
    request.signal.throwIfAborted()
    const meta = {
      request_id: request.headers.get('X-Request-Id') ?? crypto.randomUUID(),
      schema_version: '1.0' as const,
    }
    const route = request.method + ' ' + new URL(request.url).pathname
    if (route === 'GET /api/v1/sessions/csrf') {
      return respond(200, { ...meta, csrf_token: token })
    }
    if (scenario === 'expired') {
      return respond(401, { ...meta, code: 'UNAUTHENTICATED', message: '会话已过期，请重新登录' })
    }
    if (scenario === 'unavailable') {
      return respond(503, {
        ...meta,
        code: 'SERVICE_UNAVAILABLE',
        message: '服务暂不可用，请稍后重试',
      })
    }
    if (route === 'GET /api/v1/sessions/current') {
      return respond(200, { ...meta, account, expires_at: expiresAt })
    }
    if (route === 'GET /api/v1/accounts/me') {
      return respond(200, { ...meta, account: profile })
    }
    if (route !== 'PATCH /api/v1/accounts/me') {
      return respond(404, { ...meta, code: 'NOT_FOUND', message: '此接口尚未配置模拟响应' })
    }
    if (request.headers.get('X-CSRF-Token') !== token) {
      return respond(403, { ...meta, code: 'FORBIDDEN', message: '请重新获取防伪值' })
    }
    const edit: unknown = await request.json().catch(() => undefined)
    request.signal.throwIfAborted()
    const key = request.headers.get('Idempotency-Key')?.toLowerCase()
    if (!key || !uuid.test(key) || !isProfileEdit(edit)) {
      return respond(400, { ...meta, code: 'INVALID_INPUT', message: '请检查请求键和个人资料' })
    }
    // 写入成功后旧版本已过期。先按原键重放当时的资料，沿用本次传输的请求编号。
    const previous = receipts.get(key)
    if (previous) {
      const fields = ['expected_version', 'display_name', 'email', 'institution_name'] as const
      if (fields.some((field) => previous.edit[field] !== edit[field])) {
        return respond(409, { ...meta, code: 'CONFLICT', message: '修改内容后请使用新的请求键' })
      }
      return respond(200, { ...meta, account: previous.account })
    }
    if (edit.expected_version !== profile.version) {
      return respond(409, {
        ...meta,
        code: 'CONFLICT',
        message: '个人资料已更新，请重新读取后核对',
        current_version: profile.version,
      })
    }
    if (edit.display_name !== undefined) {
      profile.display_name = edit.display_name ?? profile.login_name
    }
    for (const field of ['email', 'institution_name'] as const) {
      const value = edit[field]
      if (value === null) delete profile[field]
      else if (value !== undefined) profile[field] = value
    }
    profile.version++
    receipts.set(key, { edit, account: structuredClone(profile) })
    return respond(200, { ...meta, account: profile })
  }
}
