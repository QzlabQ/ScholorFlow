import { useCallback, useState } from 'react'
import { ApiError } from '@/api/client'
import { ErrorState, LoadingState } from '@/components/ui'
import { useSession } from '@/features/auth'
import { CorrectionsPage } from '@/features/notification'
import { PublicLayout } from '@/layouts/PublicLayout'

export default function CorrectionsRoute() {
  const { api, account, initialized, checking, error, retry, verify } = useSession()
  const [problem, setProblem] = useState('')
  const check = useCallback(async () => {
    try {
      return await verify()
    } catch (error) {
      setProblem(
        error instanceof ApiError
          ? error.message + ' 请求编号 ' + error.requestId
          : '暂时无法核实身份。',
      )
      return false
    }
  }, [verify])

  function retryCheck() {
    setProblem('')
    retry()
  }

  const message = error || problem
  return (
    <PublicLayout authPage={!!error}>
      <main className="min-h-[calc(100dvh-var(--header-h)-1px)] bg-[#fafafa] py-8 text-text [--primary:#1a56db] [--text:#1f2937] [--ink:#111] [--muted:#60606b] [--line:#e4e4e7] [--radius-sm:6px] [@media(max-height:800px)]:py-4">
        <div className="shell max-w-[1120px]">
          {checking && <LoadingState label="正在核实身份" />}
          {!checking && message && <ErrorState message={message} onRetry={retryCheck} />}
          {initialized && (
            <div hidden={checking || !!message}>
              <CorrectionsPage api={api} loginName={account?.login_name ?? null} verify={check} />
            </div>
          )}
        </div>
      </main>
    </PublicLayout>
  )
}
