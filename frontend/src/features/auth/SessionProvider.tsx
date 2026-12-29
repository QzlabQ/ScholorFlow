import { QueryClientProvider, useQuery } from '@tanstack/react-query'
import { Activity, useCallback, useEffect, useState, type ReactNode } from 'react'
import { ApiError } from '@/api/client'
import { LoadingState } from '@/components/ui'
import { createSession, type ClientFactory } from './session'
import { SessionContext } from './useSession'

export function SessionProvider({
  createClient,
  children,
}: {
  createClient: ClientFactory
  children: ReactNode
}) {
  const [auth] = useState(() => createSession(createClient))
  const result = useQuery(auth.query, auth.cache)
  const session = result.data?.session ?? null
  const verify = useCallback(() => auth.verify(session), [auth, session])
  const verifying = result.isFetching && session !== null
  const expiresAt = session?.expires_at

  useEffect(() => {
    // 并排的窗口切换焦点时，可见性未必变化。重新向服务端核实账号。
    window.addEventListener('focus', auth.recheck)
    window.addEventListener('pageshow', auth.recheck)
    return () => {
      window.removeEventListener('focus', auth.recheck)
      window.removeEventListener('pageshow', auth.recheck)
    }
  }, [auth])

  useEffect(() => {
    if (!expiresAt) return
    const deadline = Date.parse(expiresAt)
    let timer: number
    function schedule() {
      const remaining = deadline - Date.now()
      if (remaining <= 0) auth.expire()
      // 浏览器单次定时上限不到 25 天，保持登录可达 30 天。
      else timer = window.setTimeout(schedule, Math.min(remaining, 2_147_483_647))
    }
    schedule()
    return () => window.clearTimeout(timer)
  }, [auth, expiresAt])

  const { error } = result
  const value = {
    api: auth.api,
    verify,
    checking: result.isFetching,
    initialized: result.data !== undefined,
    authenticate: auth.authenticate,
    logout: auth.logout,
    expire: auth.expire,
    account: error ? null : (session?.account ?? null),
    expired: result.data?.expired ?? false,
    loading: result.isPending,
    error:
      error instanceof ApiError
        ? error.message + ' 请求编号 ' + error.requestId
        : error
          ? '暂时无法确认登录状态，请重试。'
          : null,
    retry: () => void result.refetch(),
  }
  return (
    <QueryClientProvider client={auth.cache}>
      <SessionContext.Provider key={result.data?.generation ?? 0} value={value}>
        {verifying && <LoadingState label="正在核实登录状态" />}
        {/* 暂停旧页面的交互，同一会话恢复后保留未提交的输入。 */}
        <Activity mode={verifying ? 'hidden' : 'visible'}>{children}</Activity>
      </SessionContext.Provider>
    </QueryClientProvider>
  )
}
