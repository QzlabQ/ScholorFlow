import { isProblem, responseHeaders, successResponses } from 'virtual:api-responses'
import type { ApiResult } from './contract'
import type { components } from './generated/schema'

type Problem = components['schemas']['Problem']
type Detail = components['schemas']['ParameterIssue']
type ErrorCode = Problem['code'] | 'NETWORK_ERROR' | 'INVALID_RESPONSE'

const messages = {
  INVALID_INPUT: '请检查输入内容后再提交。',
  UNAUTHENTICATED: '登录已失效，请重新登录。',
  FORBIDDEN: '请求未获授权，请核对权限或刷新页面后重试。',
  NOT_FOUND: '资料不存在或已不可见。',
  CONFLICT: '操作发生冲突，请先核对最新状态。',
  PAYLOAD_TOO_LARGE: '文件过大，请更换文件。',
  UNSUPPORTED_MEDIA_TYPE: '不支持该内容类型，请检查文件格式。',
  INVALID_EVIDENCE: '证明材料未通过校验，请修改后再提交。',
  RATE_LIMITED: '请求过于频繁，请稍后重试。',
  INTERNAL_ERROR: '服务发生错误，请稍后核对处理结果。',
  SERVICE_UNAVAILABLE: '服务暂不可用，请稍后重试。',
  SOURCE_NOT_APPROVED: '该来源尚未获准使用。',
  AUDIT_WRITE_FAILED: '操作记录保存失败，请核对处理结果。',
  NETWORK_ERROR: '网络连接中断，请检查连接并核对处理结果。',
  INVALID_RESPONSE: '服务响应格式异常，请核对处理结果。',
} satisfies Record<ErrorCode, string>

export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: ErrorCode,
    readonly requestId: string,
    message = messages[code],
    readonly currentVersion?: number,
    readonly details: Detail[] = [],
    readonly retryAfter: number | null = null,
    readonly loginNameTaken = false,
  ) {
    super(message)
    this.name = 'ApiError'
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function hint({ code, current_version: version }: Problem, operation: string, wait: number | null) {
  if (code === 'UNAUTHENTICATED' && operation === 'POST /sessions') return '登录名或密码错误。'
  if (code === 'RATE_LIMITED' && wait !== null) return '请求过于频繁，请在 ' + wait + ' 秒后重试。'
  if (code === 'CONFLICT') {
    if (operation === 'GET /search') return '检索凭据已失效，请从第一页重新查询。'
    if (operation === 'POST /registrations') {
      return '请先检查当前会话。若已注册，请用原账号登录，避免重复提交。'
    }
    if (version !== undefined) return '资料已更新到第 ' + version + ' 版，请核对后再提交。'
    if (operation === 'POST /corrections')
      return '请核对资料的当前版本。若刚才提交后未收到回执，稍后可用原内容重试。'
  }
  return messages[code]
}

function problem(
  status: number,
  requestId: string,
  operation: string,
  wait: number | null,
  value: unknown,
) {
  // 反向代理可能只返回错误页。页面只显示本地提示，不能展示原始正文或异常堆栈。
  const fallback = [502, 503, 504].includes(status) ? 'SERVICE_UNAVAILABLE' : 'INVALID_RESPONSE'
  if (!isProblem(value)) {
    return new ApiError(status, fallback, requestId)
  }
  const { code, current_version: version, details } = value
  // 重名与回执冲突共用 409，只有明确重名时才标记登录名输入框。
  const loginNameTaken =
    operation === 'POST /registrations' &&
    status === 409 &&
    code === 'CONFLICT' &&
    value.message === '登录名已被使用'
  const message = loginNameTaken
    ? '登录名已使用，请登录或更换登录名。'
    : hint(value, operation, wait)
  return new ApiError(status, code, requestId, message, version, details, wait, loginNameTaken)
}

export async function readResponse(
  response: Response,
  method: string,
  path: string,
  requestId: string,
): Promise<ApiResult<unknown>> {
  const { headers, status } = response
  const operation = method + ' ' + path
  const key = response.ok ? operation + ' ' + status : String(status)
  const seconds = headers.get('Retry-After')
  const retryAfter =
    seconds && /^\d+$/.test(seconds) && Number.isSafeInteger(Number(seconds))
      ? Number(seconds)
      : null
  // Fetch 将响应头名称转成小写，只有 Retry-After 需要按接口要求转成整数。
  const fields: Record<string, unknown> = Object.fromEntries(headers)
  if (seconds !== null) fields['retry-after'] = retryAfter
  const type = headers.get('Content-Type')?.split(';')[0]?.trim().toLowerCase()
  const correction = operation === 'POST /corrections'
  const invalid = new ApiError(
    status,
    'INVALID_RESPONSE',
    requestId,
    correction
      ? '纠错可能已受理，请凭请求编号 ' + requestId + ' 核实结果，避免重复提交。'
      : undefined,
  )
  const matches =
    headers.get('X-Request-Id') === requestId &&
    headers.get('Location') !== '' &&
    responseHeaders[key]?.(fields)
  let data: unknown
  if (matches && status !== 204 && type === 'application/json') {
    try {
      data = await response.json()
    } catch (error) {
      if (!(error instanceof SyntaxError)) throw error
    }
    if (!isRecord(data) || data.request_id !== requestId || data.schema_version !== '1.0')
      data = undefined
  }
  if (!response.ok) throw problem(status, requestId, operation, retryAfter, data)
  const expected = successResponses[key]
  if (!matches || expected === undefined) throw invalid
  if (typeof expected === 'function') {
    if (!expected(data)) throw invalid
  } else if (expected !== null) {
    if (!type || !expected.includes(type)) throw invalid
    data = await response.blob()
  }
  return {
    data,
    status,
    requestId,
    retryAfter,
    location: headers.get('Location'),
    receiptToken: correction ? headers.get('Receipt-Token') : null,
    contentDisposition: headers.get('Content-Disposition'),
  }
}
