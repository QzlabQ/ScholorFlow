import { useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { ApiError } from '@/api/client'
import type { components } from '@/api/generated/schema'
import { Button, ConfirmDialog, ErrorState, Input, LoadingState, Pagination } from '@/components/ui'
import { type CorrectionApi, errorText } from '../corrections'

type Attempt = components['schemas']['Attempts']['items'][number]
const states = { failed: '失败', pending: '待投递', sent: '已送达' }
type Props = {
  api: CorrectionApi
  verify: () => Promise<boolean>
  event: string
  lock: (busy: boolean) => void
}

async function history(api: CorrectionApi, event: string, signal: AbortSignal) {
  const rows: Attempt[] = []
  for (let page = 1; ; page++) {
    const { data } = await api.get('/notifications/{event_id}/attempts', {
      path: { event_id: event },
      query: { page, page_size: 100 },
      signal,
    })
    if (
      data.page !== page ||
      data.items.some((row) => row.event_id !== event) ||
      (!data.items.length && data.has_next)
    )
      throw new Error('投递记录不匹配')
    rows.push(...data.items)
    if (!data.has_next) {
      if (rows.length !== data.total) throw new Error('投递记录已变化')
      return rows
    }
  }
}

function eligible(rows: Attempt[], row: Attempt) {
  if (row.state !== 'failed' || row.attempt_no < 4 || row.attempt_no >= 32767) return false
  const channel = rows.filter((r) => r.channel === row.channel)
  return (
    channel.length === row.attempt_no &&
    channel.every((r) => r.state === 'failed' && r.attempt_no <= row.attempt_no) &&
    new Set(channel.map((r) => r.attempt_no)).size === row.attempt_no
  )
}

export function Deliveries({ api, verify, event, lock }: Props) {
  const [page, go] = useState(1)
  const [selected, choose] = useState<Attempt>()
  const [reason, edit] = useState('')
  const [confirm, ask] = useState(false)
  const [busy, setBusy] = useState(false)
  const [message, report] = useState('')
  const [warning, warn] = useState('')
  const [retry, setRetry] = useState(false)
  const pending = useRef<(() => Promise<{ number: number; delay: number }>) | null>(null)
  const { data, error, refetch, isFetching } = useQuery({
    queryKey: ['attempts', event],
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    queryFn: ({ signal }) => history(api, event, signal),
  })
  function prepare(row: Attempt) {
    const request = api.prepare('post', '/notifications/{event_id}/redeliveries', {
      path: { event_id: event },
      body: { channel: row.channel, expected_attempt_no: row.attempt_no, reason: reason.trim() },
    })
    return async () => {
      const { data, retryAfter } = await request.send()
      if (
        data.event_id !== event ||
        data.channel !== row.channel ||
        data.attempt_no !== row.attempt_no + 1
      )
        throw new Error('回执不符')
      return { number: data.attempt_no, delay: retryAfter ?? 1 }
    }
  }
  async function resend() {
    ask(false)
    if (!selected || busy || (!retry && (!data || !eligible(data, selected)))) return
    setBusy(true)
    lock(true)
    warn('')
    report('')
    try {
      if (!(await verify())) throw new Error('身份已变化')
      pending.current ??= prepare(selected)
      const { number, delay } = await pending.current()
      report(selected.channel + ' 第 ' + number + ' 次投递已受理，请刷新历史核对投递结果。')
      pending.current = null
      setRetry(false)
      choose(undefined)
      edit('')
      await new Promise((resolve) => setTimeout(resolve, delay * 1000))
      await refetch()
    } catch (e) {
      const transient = e instanceof ApiError && (e.status === 0 || e.status >= 500)
      if (!transient) pending.current = null
      setRetry(transient)
      warn(
        errorText(e) +
          (e instanceof ApiError && e.status === 409 ? ' 序号已变化，请核对最新投递记录。' : ''),
      )
      if (!transient) {
        choose(undefined)
        await refetch()
      }
    } finally {
      setBusy(false)
      lock(false)
    }
  }
  return (
    <div className="grid gap-3 mt-5 wrap-anywhere">
      <div>
        <Button
          variant="secondary"
          disabled={busy || isFetching || retry}
          onClick={() => {
            choose(undefined)
            void refetch()
          }}
        >
          刷新历史
        </Button>
      </div>
      {message && <p role="status">{message}</p>}
      {warning && (
        <p role="alert" className="text-danger">
          {warning}
        </p>
      )}
      {error ? (
        <ErrorState message={errorText(error)} onRetry={() => void refetch()} />
      ) : !data ? (
        <LoadingState label="正在核对各渠道投递记录" />
      ) : (
        <>
          <p className="text-sm text-muted">
            共 {data.length} 条记录。仅在前四次投递及后续人工重发均失败时可重发。
          </p>
          <ol className="divide-y divide-line">
            {data.slice((page - 1) * 20, page * 20).map((row) => (
              <li key={JSON.stringify([row.channel, row.attempt_no])} className="py-3">
                <strong>
                  {row.channel} · 第 {row.attempt_no} 次 · {states[row.state]}
                </strong>
                <p>
                  计划 {new Date(row.scheduled_at).toLocaleString()}{' '}
                  {row.attempted_at && ' · 执行 ' + new Date(row.attempted_at).toLocaleString()}
                </p>
                {row.error_code && <p>错误代码 {row.error_code}</p>}
                {row.requested_by && <p>重发申请人 {row.requested_by}</p>}
                {eligible(data, row) && (
                  <Button
                    disabled={busy || isFetching || retry}
                    variant="secondary"
                    onClick={() => {
                      choose(row)
                      edit('')
                      warn('')
                      report('')
                    }}
                  >
                    人工重发
                  </Button>
                )}
              </li>
            ))}
          </ol>
          <Pagination
            page={page}
            pageCount={Math.max(page, Math.ceil(data.length / 20))}
            onPageChange={go}
          />
        </>
      )}
      {selected && (
        <div className="grid gap-3">
          <strong>
            {selected.channel} · 上次失败序号 {selected.attempt_no}
          </strong>
          <Input
            disabled={busy || retry}
            label="重发原因"
            maxLength={2000}
            value={reason}
            onChange={(e) => edit(e.target.value)}
          />
          <div>
            <Button
              disabled={busy || isFetching || !reason.trim()}
              onClick={() => (retry ? void resend() : ask(true))}
            >
              {retry ? '重试原请求' : '申请重发'}
            </Button>
          </div>
        </div>
      )}
      <ConfirmDialog
        open={confirm}
        title="确认人工重发"
        description={'消息 ' + event + ' · ' + selected?.channel + ' · ' + reason}
        confirmLabel="确认重发"
        onCancel={() => ask(false)}
        onConfirm={() => void resend()}
      />
    </div>
  )
}
