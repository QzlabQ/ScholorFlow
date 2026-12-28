import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Button, Card, Pagination, ErrorState, LoadingState } from '@/components/ui'
import { type CorrectionApi, errorText, stateNames } from '../corrections'
import { useVerifiedAction } from '../hooks/useVerifiedAction'

export function Inbox({ api, verify }: { api: CorrectionApi; verify: () => Promise<boolean> }) {
  const [unread, toggle] = useState(false)
  const [page, go] = useState(1)
  const action = useVerifiedAction(verify)
  const { data, error, refetch, isFetching } = useQuery({
    queryKey: ['my-notices', page, unread],
    retry: false,
    gcTime: 0,
    queryFn: async ({ signal }) =>
      (
        await api.get('/notifications', {
          signal,
          query: { page, page_size: 20, unread_only: unread },
        })
      ).data,
  })
  function read(id: string) {
    void action.run(async (signal) => {
      const request = api.prepare('put', '/notifications/{event_id}/read-status', {
        path: { event_id: id },
        body: { read: true },
      })
      const { data: result } = await request.send(signal)
      if (result.notice.event_id !== id || !result.notice.read_at) throw new Error('已读状态未确认')
      if (unread && page > 1 && data?.items.length === 1) go(page - 1)
      else await refetch()
    })
  }
  return (
    <Card title="办理进度">
      <label>
        <input
          type="checkbox"
          disabled={action.pending}
          checked={unread}
          onChange={(e) => {
            action.clearError()
            toggle(e.target.checked)
            go(1)
          }}
        />{' '}
        只看未读
      </label>
      {action.error && (
        <p role="alert" className="text-danger">
          {action.error}
        </p>
      )}
      {error ? (
        <ErrorState message={errorText(error)} onRetry={() => void refetch()} />
      ) : !data ? (
        <LoadingState label="正在读取消息" />
      ) : (
        <>
          <p className="mt-4 text-sm text-muted">
            {data.total ? '共 ' + data.total + ' 条消息' : unread ? '没有未读消息' : '暂无消息'}
          </p>
          <ul className="divide-y divide-line">
            {data.items.map((item) => (
              <li
                className="flex flex-wrap justify-between items-center gap-3 py-4 wrap-anywhere"
                key={item.event_id}
              >
                <div>
                  <strong>
                    {item.read_at ? '已读' : '未读'} ·{' '}
                    {Object.entries(stateNames).find(([key]) => key === item.status)?.[1] ??
                      item.status}
                  </strong>
                  <p>办理对象 {item.target_id}</p>
                  <p className="text-sm text-muted">
                    消息 {item.event_id} · {new Date(item.created_at).toLocaleString()}
                  </p>
                </div>
                {item.read_at ? (
                  <span className="text-muted text-sm">
                    阅读于 {new Date(item.read_at).toLocaleString()}
                  </span>
                ) : (
                  <Button
                    disabled={action.pending || isFetching}
                    onClick={() => read(item.event_id)}
                  >
                    标为已读
                  </Button>
                )}
              </li>
            ))}
          </ul>
          <fieldset disabled={action.pending}>
            <Pagination
              page={page}
              pageCount={Math.max(page, Math.ceil(data.total / data.page_size))}
              onPageChange={go}
            />
          </fieldset>
        </>
      )}
    </Card>
  )
}
