import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Button, Card, LoadingState, ErrorState, Pagination } from '@/components/ui'
import { errorText, stateNames, targetNames, type CorrectionState } from '../corrections'
import type { Access } from '../review'
import { CorrectionCase } from '../components/CorrectionCase'

export function ReviewCorrections(access: Access) {
  const [id, select] = useState('')
  const [page, setPage] = useState(1)
  const [state, filter] = useState<CorrectionState | ''>('')
  if (id) return <CorrectionCase {...access} id={id} back={() => select('')} />
  return (
    <Card title="纠错与申诉">
      <div className="flex flex-wrap gap-2 mb-4">
        {(['', 'submitted', 'processing', 'accepted', 'rejected'] as const).map((s) => (
          <Button
            key={s}
            variant={s === state ? 'primary' : 'secondary'}
            aria-pressed={s === state}
            onClick={() => {
              filter(s)
              setPage(1)
            }}
          >
            {s ? stateNames[s] : '全部'}
          </Button>
        ))}
      </div>
      <Queue {...access} page={page} state={state} select={select} setPage={setPage} />
    </Card>
  )
}
function Queue({
  api,
  page,
  state,
  select,
  setPage,
}: Access & {
  page: number
  state: CorrectionState | ''
  select: (id: string) => void
  setPage: (page: number) => void
}) {
  const { data, error, refetch } = useQuery({
    queryKey: ['admin-corrections', state, page],
    gcTime: 0,
    retry: false,
    queryFn: async ({ signal }) =>
      (
        await api.get('/corrections', {
          query: { reporter_only: false, page, page_size: 20, ...(state && { state }) },
          signal,
        })
      ).data,
  })
  if (error) return <ErrorState message={errorText(error)} onRetry={() => void refetch()} />
  if (!data) return <LoadingState label="正在读取办理队列" />
  return (
    <>
      {data.items.length === 0 && <p>当前页没有申请。</p>}
      <ul className="divide-y divide-line">
        {data.items.map((row) => (
          <li
            key={row.correction_id}
            className="flex flex-wrap items-center justify-between gap-3 py-4"
          >
            <div>
              <strong>
                {targetNames[row.target_type]} · {stateNames[row.state]}
              </strong>
              <p className="text-sm text-muted wrap-anywhere">
                回执 {row.receipt_no} · {new Date(row.created_at).toLocaleString()}
              </p>
            </div>
            <Button variant="secondary" onClick={() => select(row.correction_id)}>
              查看申请
            </Button>
          </li>
        ))}
      </ul>
      <Pagination
        page={page}
        pageCount={Math.max(page, Math.ceil(data.total / data.page_size))}
        onPageChange={setPage}
      />
    </>
  )
}
