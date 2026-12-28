import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Button, Card, ErrorState, Input, LoadingState, Pagination } from '@/components/ui'
import { type CorrectionApi, errorText, uuid } from '../corrections'
import { Deliveries } from '../components/Deliveries'

type Filters = { object_id?: string; request_id?: string }
type Access = { api: CorrectionApi; verify: () => Promise<boolean> }
export function NotificationRecords(access: Access) {
  const [logs, switchTab] = useState(false)
  const [event, select] = useState('')
  const [error, warn] = useState('')
  const [filters, setFilters] = useState<Filters>({})
  const [busy, lock] = useState(false)
  return (
    <Card title={logs ? '操作记录' : '投递历史'}>
      <div className="flex gap-2 mb-5">
        {['投递历史', '操作记录'].map((title, i) => (
          <Button
            key={title}
            disabled={busy}
            aria-pressed={logs === !!i}
            variant={logs === !!i ? 'primary' : 'secondary'}
            onClick={() => {
              warn('')
              switchTab(!!i)
            }}
          >
            {title}
          </Button>
        ))}
      </div>
      {logs ? (
        <Logs api={access.api} filters={filters} search={setFilters} />
      ) : (
        <>
          <form
            className="flex items-end gap-3 flex-wrap"
            onSubmit={(e) => {
              e.preventDefault()
              const value = String(new FormData(e.currentTarget).get('event')).trim().toLowerCase()
              if (!uuid.test(value)) {
                warn('请填写完整的消息编号。')
                return
              }
              select(value)
            }}
          >
            <Input
              label="消息编号"
              name="event"
              disabled={busy}
              defaultValue={event}
              onChange={() => {
                warn('')
                select('')
              }}
            />
            <Button type="submit" disabled={busy}>
              查询投递
            </Button>
          </form>
          {error && <p role="alert">{error}</p>}
          {event && <Deliveries key={event} event={event} {...access} lock={lock} />}
        </>
      )}
    </Card>
  )
}

function Logs({
  api,
  filters,
  search,
}: {
  api: CorrectionApi
  filters: Filters
  search: (f: Filters) => void
}) {
  const [page, go] = useState(1)
  const [warning, warn] = useState('')
  const { data, error, refetch } = useQuery({
    queryKey: ['audit', filters, page],
    gcTime: 0,
    retry: false,
    queryFn: async ({ signal }) =>
      (await api.get('/audit-logs', { signal, query: { ...filters, page, page_size: 20 } })).data,
  })
  return (
    <>
      <form
        className="flex flex-wrap gap-3 items-end mb-4"
        onSubmit={(e) => {
          e.preventDefault()
          const form = new FormData(e.currentTarget)
          const object_id = String(form.get('object')).trim()
          const request_id = String(form.get('request')).trim()
          if ((object_id && !uuid.test(object_id)) || (request_id && !uuid.test(request_id))) {
            warn('请核对对象编号和原请求编号。')
            return
          }
          warn('')
          search({ ...(object_id && { object_id }), ...(request_id && { request_id }) })
          if (
            page === 1 &&
            (filters.object_id ?? '') === object_id &&
            (filters.request_id ?? '') === request_id
          )
            void refetch()
          go(1)
        }}
      >
        <Input label="对象编号" name="object" defaultValue={filters.object_id} />
        <Input label="原请求编号" name="request" defaultValue={filters.request_id} />
        <Button type="submit">查询记录</Button>
      </form>
      {warning && <p role="alert">{warning}</p>}
      {error ? (
        <ErrorState message={errorText(error)} onRetry={() => void refetch()} />
      ) : !data ? (
        <LoadingState label="正在查询操作记录" />
      ) : (
        <>
          <p className="text-sm text-muted">
            共 {data.total} 条记录 · {filters.object_id ?? '全部对象'} ·{' '}
            {filters.request_id ?? '全部请求'}
          </p>
          <ol className="divide-y divide-line wrap-anywhere">
            {data.items.map((row) => (
              <li key={row.log_id} className="py-4">
                <strong>
                  {row.object_type} · {row.action}
                </strong>{' '}
                · {new Date(row.created_at).toLocaleString()}
                <p>对象 {row.object_id}</p>
                <p>操作人或系统 {row.operator_id ?? row.system_actor ?? '未提供'}</p>
                <p className="text-muted text-sm">
                  原请求 {row.related_request_id} · 记录 {row.log_id}
                </p>
              </li>
            ))}
          </ol>
          <Pagination
            page={page}
            pageCount={Math.max(page, Math.ceil(data.total / data.page_size))}
            onPageChange={go}
          />
        </>
      )}
    </>
  )
}
