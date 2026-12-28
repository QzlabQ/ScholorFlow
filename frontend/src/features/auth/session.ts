import { QueryClient } from '@tanstack/react-query'
import { ApiError, type ClientOptions, type createApiClient } from '@/api/client'
import type { components } from '@/api/generated/schema'

type Session = components['schemas']['Session']
type Credentials = components['schemas']['Credentials']
export type Account = Session['account']
export type Mode = 'login' | 'register'
export type ClientFactory = (options: ClientOptions) => ReturnType<typeof createApiClient>

type Identity = { session: Session | null; expired: boolean; generation: number }
const key = ['session'] as const

function unauthenticated(error: unknown) {
  return error instanceof ApiError && error.status === 401 && error.code === 'UNAUTHENTICATED'
}

// 同一账号重新登录或权限变化后，旧请求、表单与查询结果也不能沿用。
function scope(session: Session | null) {
  if (!session) return undefined
  const { account_id, roles, managed_portal_id } = session.account
  return [account_id, ...roles, managed_portal_id, session.expires_at].join(':')
}

export function createSession(makeClient: ClientFactory) {
  const cache = new QueryClient()
  const current = () => cache.getQueryData<Identity>(key)
  let writing = false

  function identity(session: Session | null, expired = false): Identity {
    // 首次核实前只有公开内容，不重建已可用的检索页。此后访客与账号切换均须重建。
    const previous = current()
    let generation = previous?.generation ?? 0
    if (previous && scope(previous.session) !== scope(session)) {
      generation++
      cache.removeQueries({
        predicate: (query) => query.queryKey.length !== 1 || query.queryKey[0] !== key[0],
      })
      cache.getMutationCache().clear()
    }
    return { session, expired, generation }
  }

  function commit(session: Session | null, expired = false) {
    void cache.cancelQueries({ queryKey: key })
    cache.setQueryData(key, identity(session, expired))
  }

  function expire() {
    if (current()?.session) commit(null, true)
  }

  function recheck() {
    if (!writing)
      void cache.refetchQueries({ queryKey: key, exact: true }, { cancelRefetch: false })
  }

  const api = makeClient({
    readSession: () => scope(current()?.session ?? null),
    onSessionExpired: expire,
  })

  // 访客查询会话会正常收到 401，不能清除业务客户端为原请求保留的防伪值。
  const probe = makeClient({})
  async function read(signal?: AbortSignal) {
    try {
      const { data } = await probe.get('/sessions/current', signal ? { signal } : {})
      if (!(Date.parse(data.expires_at) > Date.now()))
        throw new ApiError(200, 'INVALID_RESPONSE', data.request_id, '会话已到期，请重新核实身份。')
      return data
    } catch (error) {
      if (unauthenticated(error)) return null
      throw error
    }
  }

  async function restore(signal: AbortSignal) {
    const session = await read(signal)
    return identity(session, !session && !!(current()?.session || current()?.expired))
  }

  // 操作前只核实身份，不触发整页刷新。若核实期间切换了账号，旧请求不能继续。
  async function verify(expected: Session | null) {
    const revision = cache.getQueryState(key)?.dataUpdateCount
    const unchanged = () =>
      !writing &&
      !cache.isFetching({ queryKey: key, exact: true }) &&
      cache.getQueryState(key)?.dataUpdateCount === revision &&
      current()?.session === expected
    if (!unchanged()) return false
    let session
    try {
      session = await read()
    } catch (error) {
      if (!unchanged()) return false
      throw error
    }
    if (!unchanged()) return false
    if (scope(session) === scope(expected)) return true
    commit(session, !session)
    return false
  }

  async function authenticate(mode: Mode, body: Credentials) {
    const path = mode === 'login' ? '/sessions' : '/registrations'
    const submission = api.prepare('post', path, { body })
    const issued = await submission.send().catch((error: unknown) => {
      // 注册响应可能在 Cookie 写入后丢失。只查询会话，不重发含密码的请求。
      if (
        mode !== 'register' ||
        !submission.sent ||
        !(error instanceof ApiError) ||
        (error.code !== 'NETWORK_ERROR' && ![201, 502, 504].includes(error.status))
      )
        throw error
      return null
    })

    // 签发响应不含门户授权。首次进入和后续恢复都用当前会话的权限与到期时间。
    const { data } = await api.get('/sessions/current').catch((error: unknown) => {
      if (mode !== 'register' || !(error instanceof ApiError)) throw error
      throw new ApiError(
        error.status,
        error.code,
        error.requestId,
        unauthenticated(error)
          ? '当前未登录，请用原登录名和密码登录，避免重复注册。'
          : '暂时无法确认登录状态，请刷新页面核实，避免重复注册。',
      )
    })
    const matches = issued
      ? data.account.account_id === issued.data.account.account_id
      : data.account.login_name.toLowerCase() === body.login_name.trim().toLowerCase()
    if (!matches) {
      throw new ApiError(
        200,
        'INVALID_RESPONSE',
        data.request_id,
        '当前会话与提交的账号不符，请核对登录账号。',
      )
    }
    if (!(Date.parse(data.expires_at) > Date.now())) {
      throw new ApiError(401, 'UNAUTHENTICATED', data.request_id)
    }
    commit(data)
  }

  async function logout(all: boolean) {
    await api.prepare('delete', all ? '/sessions' : '/sessions/current', {}).send()
    commit(null)
  }

  // 窗口切换后 Cookie 可能已经属于其他账号，不能为发起写入而取消正在进行的身份核实。
  async function change(action: () => Promise<void>) {
    if (writing) throw new Error('正在切换会话')
    if (cache.isFetching({ queryKey: key, exact: true })) throw new Error('正在核实登录状态')
    writing = true
    try {
      await action()
    } finally {
      writing = false
    }
  }

  return {
    cache,
    api,
    expire,
    recheck,
    verify,
    query: {
      queryKey: key,
      queryFn: ({ signal }: { signal: AbortSignal }) => restore(signal),
      retry: false,
      networkMode: 'always' as const,
      refetchOnWindowFocus: () => !writing,
      refetchOnReconnect: () => !writing,
    },
    authenticate: (mode: Mode, body: Credentials) => change(() => authenticate(mode, body)),
    logout: (all: boolean) => change(() => logout(all)),
  }
}
