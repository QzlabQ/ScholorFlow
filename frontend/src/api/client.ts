import type { Endpoint, ReadArgs, Result, WriteArgs, WriteMethod } from './contract'
import { ApiError, readResponse } from './response'

export { ApiError }

export interface ClientOptions {
  fetch?: typeof fetch
  readSession?: () => string | undefined
  onSessionExpired?: () => void
}

interface Params {
  body?: object
  path?: Record<string, string | number>
  query?: Record<string, unknown>
  receiptToken?: string
  signal?: AbortSignal
}

function address(path: string, params: Params) {
  const route = path.replace(/\{(\w+)\}/g, (_, name: string) => {
    const value = params.path?.[name]
    if (value === undefined || !/^[\w-]+$/.test(String(value))) throw new TypeError('路径参数无效')
    return String(value)
  })
  if (!/^\/[\w-]+(?:\/[\w-]+)*$/.test(route)) throw new TypeError('接口路径无效')
  const query = new URLSearchParams()
  for (const [name, value] of Object.entries(params.query ?? {})) {
    for (const item of Array.isArray(value) ? value : [value]) {
      if (item !== undefined) query.append(name, String(item))
    }
  }
  return '/api/v1' + route + (query.size ? '?' + query : '')
}

function encode(body: object | undefined) {
  if (body && 'file' in body && body.file instanceof Blob) {
    const form = new FormData()
    form.append('file', body.file)
    return form
  }
  return JSON.stringify(body)
}

// 同时提交的操作共用一次防伪请求，取消其中一项只结束该项的等待。
async function waitForToken(pending: Promise<string>, signal?: AbortSignal) {
  if (!signal) return pending
  signal.throwIfAborted()
  return new Promise<string>((resolve, reject) => {
    const cancel = () => reject(signal.reason)
    signal.addEventListener('abort', cancel, { once: true })
    pending.then(resolve, reject).finally(() => signal.removeEventListener('abort', cancel))
  })
}

export function createApiClient({
  fetch: transport = fetch,
  readSession,
  onSessionExpired,
}: ClientOptions = {}) {
  let csrf: Promise<string> | undefined
  let identity = readSession?.()
  let generation = 0

  function reset() {
    csrf = undefined
    identity = readSession?.()
    generation++
  }

  function session() {
    if (readSession?.() !== identity) reset()
    return generation
  }

  function checkSession(start: number) {
    if (start !== session()) throw new DOMException('会话已切换', 'AbortError')
  }

  async function send(
    method: string,
    path: string,
    url: string,
    headers: Headers,
    body: BodyInit | undefined,
    signal?: AbortSignal,
  ) {
    const start = session()
    signal?.throwIfAborted()
    const requestId = crypto.randomUUID()
    headers.set('X-Request-Id', requestId)
    headers.set('X-Schema-Version', '1.0')
    const login = method === 'POST' && path === '/sessions'
    const registration = path === '/registrations'
    const changesSession =
      login || registration || method === 'DELETE' || path === '/accounts/me/password'
    let response: Response | undefined
    try {
      response = await transport(url, {
        method,
        headers,
        mode: 'same-origin',
        credentials: 'same-origin',
        redirect: 'error',
        cache: 'no-store',
        signal: signal ?? null,
        body: body ?? null,
      })
      const result = await readResponse(response, method, path, requestId)
      signal?.throwIfAborted()
      checkSession(start)
      if (changesSession) reset()
      return result
    } catch (error) {
      checkSession(start)
      // 读取正文失败或取消时，浏览器可能已经接收到了新的 Cookie。
      if (changesSession && response?.ok) reset()
      if (changesSession && !response) csrf = undefined
      signal?.throwIfAborted()
      if (error instanceof DOMException && error.name === 'AbortError') throw error
      if (error instanceof ApiError) {
        if (
          error.status === 401 &&
          error.code === 'UNAUTHENTICATED' &&
          !login &&
          path !== '/accounts/me/password'
        ) {
          reset()
          onSessionExpired?.()
        } else if (error.status === 403) {
          csrf = undefined
        }
        throw error
      }
      if (registration) {
        throw new ApiError(
          0,
          'NETWORK_ERROR',
          requestId,
          '请先查询当前会话。若尚未登录，请用原登录名和密码登录。',
        )
      }
      throw new ApiError(0, 'NETWORK_ERROR', requestId)
    }
  }

  function get<P extends Endpoint<'get'>>(path: P, ...args: ReadArgs<P>): Promise<Result<'get', P>>
  function get(path: string, options: Params = {}) {
    const headers = new Headers()
    if (path === '/receipts/{receipt_no}' && options.receiptToken) {
      headers.set('Receipt-Token', options.receiptToken)
    }
    return send('GET', path, address(path, options), headers, undefined, options.signal)
  }

  function token() {
    if (!csrf) {
      const pending = get('/sessions/csrf').then(({ data, requestId }) => {
        if (typeof data.csrf_token !== 'string' || !data.csrf_token.trim()) {
          throw new ApiError(200, 'INVALID_RESPONSE', requestId)
        }
        return data.csrf_token
      })
      csrf = pending
      pending.catch(() => {
        if (csrf === pending) csrf = undefined
      })
    }
    return csrf
  }

  // 一份提交保存一次编辑的快照。双击复用在途请求，网络中断后由调用方决定何时重试。
  function prepare<M extends WriteMethod, P extends Endpoint<M>>(
    method: M,
    path: P,
    options: WriteArgs<M, P>,
  ) {
    const start = session()
    const url = address(path, options)
    const body = encode(options.body)
    const key =
      method === 'delete' || (method === 'post' && path === '/sessions')
        ? undefined
        : crypto.randomUUID()
    // 已发出的操作须能按原键找回执。注册响应丢失时先查询会话，不能重发密码。
    const replayable = key !== undefined && path !== '/registrations'
    let pending: Promise<Result<M, P>> | undefined
    let activeSignal: AbortSignal | undefined
    let sent = false

    async function submit(signal?: AbortSignal) {
      sent = false
      signal?.throwIfAborted()
      checkSession(start)
      const value = await waitForToken(token(), signal)
      signal?.throwIfAborted()
      checkSession(start)
      const headers = new Headers({ 'X-CSRF-Token': value })
      if (key) headers.set('Idempotency-Key', key)
      if (typeof body === 'string') headers.set('Content-Type', 'application/json')
      sent = true
      return send(method.toUpperCase(), path, url, headers, body, signal) as Promise<Result<M, P>>
    }

    return {
      // 注册页需要区分防伪值获取失败与注册请求发出后响应丢失。
      get sent() {
        return sent
      },
      send(signal?: AbortSignal) {
        // abort() 同步生效，旧请求可能在用户重试之后才结束。
        const retryCancelled = activeSignal?.aborted && (!sent || replayable)
        if (pending && !retryCancelled && start === session()) return pending

        const attempt = submit(signal)
        pending = attempt
        activeSignal = signal
        attempt.then(
          () => {
            if (pending === attempt) activeSignal = undefined
          },
          (error: unknown) => {
            if (pending !== attempt) return
            activeSignal = undefined
            const cancelled =
              (signal?.aborted && error === signal.reason) ||
              (error instanceof DOMException && error.name === 'AbortError')
            // 防伪值失效、限流或原纠错仍在办理时，下次手动重试须沿用原键。
            const retryCorrection =
              method === 'post' &&
              path === '/corrections' &&
              error instanceof ApiError &&
              (error.status === 403 ||
                error.status === 429 ||
                (error.status === 409 && error.currentVersion === undefined))
            const transient =
              error instanceof ApiError && (error.status === 0 || error.status >= 500)
            // 获取防伪值失败时，业务请求还未发出，重试不涉及回执重放。
            if (!sent || (replayable && (cancelled || transient || retryCorrection)))
              pending = undefined
          },
        )
        return attempt
      },
    }
  }

  return { get, prepare }
}
