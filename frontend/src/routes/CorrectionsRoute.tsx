import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError } from '@/api/client'
import { createAppClient } from '@/app/api'
import { ErrorState, LoadingState } from '@/components/ui'
import { CorrectionsPage } from '@/features/notification'
import { PublicLayout } from '@/layouts/PublicLayout'

type Identity = { key: string; name: string | null; deadline?: number }

async function identify(
  api: ReturnType<typeof createAppClient>,
  signal: AbortSignal,
): Promise<Identity> {
  try {
    const { data } = await api.get('/sessions/current', { signal })
    const { account_id, roles, managed_portal_id, login_name } = data.account
    const deadline = Date.parse(data.expires_at)
    if (!(deadline > Date.now()))
      throw new ApiError(200, 'INVALID_RESPONSE', data.request_id, '会话已到期，请重新核实身份。')
    return {
      key: JSON.stringify([account_id, roles, managed_portal_id, data.expires_at]),
      name: login_name,
      deadline,
    }
  } catch (error) {
    if (!(error instanceof ApiError && error.status === 401 && error.code === 'UNAUTHENTICATED'))
      throw error
  }
  return { key: 'guest', name: null }
}

// 会话核实集中在路由层。身份改变后整页重建，旧表单、回执和请求实例一起失效。
export default function CorrectionsRoute() {
  // 访客核实身份时正常返回 401，不能让它清除业务客户端为同一次提交保存的防伪值。
  const [probe] = useState(() => createAppClient())
  const [identity, setIdentity] = useState<Identity>()
  const [checking, setChecking] = useState(true)
  const [error, setError] = useState('')
  const request = useRef<AbortController | null>(null)

  const check = useCallback(
    async (silent = false) => {
      request.current?.abort()
      const controller = new AbortController()
      request.current = controller
      if (!silent) setChecking(true)
      try {
        const current = await identify(probe, controller.signal)
        if (controller.signal.aborted) return
        setError('')
        setIdentity(current)
        return current.key
      } catch (error) {
        if (!controller.signal.aborted) {
          setError(
            error instanceof ApiError
              ? error.message + ' 请求编号 ' + error.requestId
              : '暂时无法核实身份。',
          )
        }
      } finally {
        if (!controller.signal.aborted) setChecking(false)
      }
    },
    [probe],
  )

  useEffect(() => {
    const recheck = () => {
      if (document.hidden) {
        request.current?.abort()
        setChecking(true)
      } else void check()
    }
    const restore = (event: PageTransitionEvent) => {
      if (event.persisted) recheck()
    }
    recheck()
    window.addEventListener('focus', recheck)
    window.addEventListener('pageshow', restore)
    document.addEventListener('visibilitychange', recheck)
    return () => {
      request.current?.abort()
      window.removeEventListener('focus', recheck)
      window.removeEventListener('pageshow', restore)
      document.removeEventListener('visibilitychange', recheck)
    }
  }, [check])

  const deadline = identity?.deadline
  useEffect(() => {
    if (!deadline) return
    let timer: number
    function schedule() {
      const remaining = (deadline ?? 0) - Date.now()
      if (remaining <= 0) void check()
      else timer = window.setTimeout(schedule, Math.min(remaining, 2147483647))
    }
    schedule()
    return () => window.clearTimeout(timer)
  }, [check, deadline])

  const key = identity?.key
  const verify = useCallback(async () => (await check(true)) === key, [check, key])

  return (
    <PublicLayout>
      <main className="min-h-[calc(100dvh-var(--header-h)-1px)] bg-[#fafafa] py-8 text-text [--primary:#1a56db] [--text:#1f2937] [--ink:#111] [--muted:#60606b] [--line:#e4e4e7] [--radius-sm:6px] [@media(max-height:800px)]:py-4">
        <div className="shell max-w-[1120px]">
          {checking && <LoadingState label="正在核实身份" />}
          {!checking && error && <ErrorState message={error} onRetry={() => void check()} />}
          {identity && (
            <div hidden={checking || !!error}>
              <SessionPage
                key={identity.key}
                identity={identity}
                verify={verify}
                onExpire={() => {
                  setIdentity(undefined)
                  setError('登录已失效，请重新核实身份。')
                }}
              />
            </div>
          )}
        </div>
      </main>
    </PublicLayout>
  )
}

function SessionPage({
  identity,
  verify,
  onExpire,
}: {
  identity: Identity
  verify: () => Promise<boolean>
  onExpire: () => void
}) {
  const [api] = useState(() => createAppClient({ onSessionExpired: onExpire }))
  return <CorrectionsPage api={api} loginName={identity.name} verify={verify} />
}
