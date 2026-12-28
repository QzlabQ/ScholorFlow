import { useCallback, useState } from 'react'
import { ApiError } from '@/api/client'
import { ErrorState, LoadingState } from '@/components/ui'
import { useSession } from '@/features/auth'
import { ClaimPage } from '@/features/claim/ClaimPage'
import { PublicLayout } from '@/layouts/PublicLayout'

export default function ClaimsRoute() {
  const { api, account, initialized, checking, error, retry, verify } = useSession()
  const [problem, setProblem] = useState('')
  const check = useCallback(async () => {
    try {
      return await verify()
    } catch (cause) {
      setProblem(
        cause instanceof ApiError
          ? `${cause.message} 请求编号 ${cause.requestId}`
          : '暂时无法核实身份。',
      )
      return false
    }
  }, [verify])
  return (
    <PublicLayout authPage={!!error}>
      <main className="min-h-[calc(100dvh-var(--header-h)-1px)] bg-[#fafafa] py-8 text-text [--primary:#1a56db] [--text:#1f2937] [--ink:#111] [--muted:#60606b] [--line:#e4e4e7]">
        <div className="shell max-w-[1120px]">
          {checking && <LoadingState label="正在核实身份" />}
          {!checking && (error || problem) && (
            <ErrorState
              message={error || problem}
              onRetry={() => {
                setProblem('')
                retry()
              }}
            />
          )}
          {initialized && (
            <div hidden={checking || !!error || !!problem}>
              <ClaimPage api={api} account={account} verify={check} />
            </div>
          )}
        </div>
      </main>
    </PublicLayout>
  )
}
