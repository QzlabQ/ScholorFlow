import { useTransition } from 'react'
import { Navigate, useHref, useLinkClickHandler, useLocation } from 'react-router'
import { ErrorState, LoadingState } from '@/components/ui'
import { AuthForm } from '../components/AuthForm'
import type { Mode } from '../session'
import { useSession } from '../useSession'

// 只接受站内路由记录的位置，不把外部网址、凭据或表单写到登录地址。
function destination(state: unknown) {
  if (!state || typeof state !== 'object' || !('from' in state)) return '/'
  const path = state.from
  if (
    typeof path !== 'string' ||
    !/^\/(?!\/)/.test(path) ||
    path.includes('\\') ||
    /[\t\r\n]/.test(path)
  )
    return '/'
  const url = new URL(path, window.location.origin)
  if (
    url.origin !== window.location.origin ||
    /^\/(?:\/|(?:login|register)\/*$)/i.test(url.pathname)
  )
    return '/'
  return url.pathname + url.search + url.hash
}

export function AuthPage({ mode }: { mode: Mode }) {
  const { account, loading, error, retry, expired, authenticate } = useSession()
  const location = useLocation()
  const from = destination(location.state)
  const login = mode === 'login'
  const other = login ? '/register' : '/login'
  const href = useHref(other)
  const switchMode = useLinkClickHandler(other, { replace: true, state: { from } })
  // 地址变化后旧表单可能仍在屏幕上。切换期间停用同名字段，避免输入落在即将卸载的表单上。
  const [switching, startTransition] = useTransition()
  if (account) return <Navigate to={from} replace />

  return (
    <main className="grid min-h-[calc(100dvh-58px)] place-items-center bg-[#fafafa] py-8 text-[#1f2937] [--primary:#1a56db] [--muted:#61616b]">
      <section
        aria-labelledby="auth-title"
        className="w-[min(432px,100vw-32px)] rounded-xl border border-[#eaeaea] bg-white px-5 py-8 sm:px-9"
      >
        <h1
          id="auth-title"
          className="text-center text-[24px] font-bold tracking-tight text-[#111]"
        >
          {login ? '登录 ScholarFlow' : '注册科研人员账号'}
        </h1>
        <p className="mt-2 mb-6 text-center text-muted">
          {login ? '还没有账号？' : '已有账号？'}
          <a
            className="ml-1 font-semibold text-primary hover:underline"
            href={href}
            onClick={(event) => startTransition(() => switchMode(event))}
          >
            {login ? '注册' : '登录'}
          </a>
        </p>
        {loading ? (
          <LoadingState label="正在确认登录状态" />
        ) : error ? (
          <ErrorState message={error} onRetry={retry} />
        ) : (
          <>
            {expired && login && (
              <p className="mb-4 text-warning" role="status">
                登录已过期，请重新登录。
              </p>
            )}
            <AuthForm
              mode={mode}
              switching={switching}
              onSubmit={(credentials) => authenticate(mode, credentials)}
            />
          </>
        )}
      </section>
    </main>
  )
}
