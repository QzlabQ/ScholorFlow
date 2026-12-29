import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Button, ErrorState, LoadingState, Pagination } from '@/components/ui'
import type { Access } from './sources'
import { time } from './tasks'
import { Progress } from './Progress'

type Props = { api: Access['api']; id: string }
export function Batches({ api, id, last }: Props & { last?: string | undefined }) {
  const [page, go] = useState(1)
  const [batch, select] = useState('')
  const { data, error, refetch } = useQuery({
    queryKey: ['batches', id, last, page],
    retry: false,
    gcTime: 0,
    queryFn: async ({ signal }) => {
      const { data } = await api.get('/collection-tasks/{task_id}/batches', {
        path: { task_id: id },
        query: { page, page_size: 10 },
        signal,
      })
      if (data.items.some((b) => b.task_id !== id)) throw new Error('批次归属不符')
      return data
    },
  })
  if (error) return <ErrorState message="无法核对批次" onRetry={() => void refetch()} />
  if (!data) return <LoadingState label="正在读取批次" />
  return (
    <section>
      <h3 className="font-bold">已保存批次 · {data.total}</h3>
      {data.items.map((b) => (
        <article key={b.batch_id} className="border-t border-line py-4">
          <p>
            第 {b.batch_no} 批 · {time(b.committed_at)}
          </p>
          <p className="text-sm text-muted">
            {b.batch_id} · {b.checkpoint_label ?? '无位置说明'}
          </p>
          <Progress counts={b.counts} />
          <Button variant="text" onClick={() => select(batch === b.batch_id ? '' : b.batch_id)}>
            {batch === b.batch_id ? '收起明细' : '批次明细'}
          </Button>
          {batch === b.batch_id && <Entries api={api} id={id} batch={batch} />}
        </article>
      ))}
      <Pagination
        page={page}
        pageCount={Math.max(page, Math.ceil(data.total / data.page_size))}
        onPageChange={go}
      />
    </section>
  )
}

function Entries({ api, id, batch }: Props & { batch: string }) {
  const [page, go] = useState(1)
  const [record, select] = useState('')
  const { data, error, refetch } = useQuery({
    queryKey: ['entries', id, batch, page],
    gcTime: 0,
    retry: false,
    queryFn: async ({ signal }) => {
      const { data } = await api.get('/collection-tasks/{task_id}/batches/{batch_id}/entries', {
        path: { task_id: id, batch_id: batch },
        query: { page, page_size: 20 },
        signal,
      })
      if (data.task_id !== id || data.batch_id !== batch) throw new Error('明细批次不符')
      return data
    },
  })
  if (error) return <ErrorState message="无法核对明细" onRetry={() => void refetch()} />
  if (!data) return <LoadingState label="正在读取明细" />
  return (
    <div className="pl-4 border-l border-line">
      {!data.items.length && <p>本批次没有明细。</p>}
      {data.items.map((entry) => (
        <div key={entry.row_no} className="mb-3">
          <p>
            第 {entry.row_no} 行 ·{' '}
            {{ accepted: '接收', rejected: '拒绝', duplicate: '重复', held: '暂存' }[entry.result]}{' '}
            · 规则 {entry.rule_version}
          </p>
          {entry.warnings.length > 0 && <p>警告 {entry.warnings.join('、')}</p>}
          {entry.errors.length > 0 && <p>错误 {entry.errors.join('、')}</p>}
          {entry.record_id && (
            <Button variant="secondary" onClick={() => select(entry.record_id!)}>
              查看原件摘要
            </Button>
          )}
          {record && record === entry.record_id && <Original api={api} id={record} batch={batch} />}
        </div>
      ))}
      <Pagination
        page={page}
        pageCount={Math.max(page, Math.ceil(data.total / data.page_size))}
        onPageChange={go}
      />
    </div>
  )
}
function Original({ api, id, batch }: Props & { batch: string }) {
  const { data, error, refetch } = useQuery({
    queryKey: ['original', id, batch],
    gcTime: 0,
    retry: false,
    queryFn: async ({ signal }) => {
      const { data } = await api.get('/source-records/{record_id}', {
        path: { record_id: id },
        signal,
      })
      if (data.record_id !== id || !data.batch_ids.includes(batch))
        throw new Error('原件与批次不符')
      return data
    },
  })
  if (error)
    return (
      <ErrorState
        message="原件不可用或归属不符，请核对权限与批次。"
        onRetry={() => void refetch()}
      />
    )
  if (!data) return <LoadingState label="正在核对原件" />
  return (
    <div className="text-sm mt-2 grid gap-1 bg-primary-soft p-3">
      <p>
        原件 {id} · 来源 {data.source_id}
      </p>
      <p>
        原始编号 {data.source_record_id ?? '未提供'} · {data.source_url}
      </p>
      <p>
        采集 {time(data.collected_at)} · 最近核实 {time(data.last_seen_at)}
      </p>
      <p>许可 {data.license_note}</p>
      <p>摘要 {data.digest}</p>
      <p>批次 {data.batch_ids.join('、')}</p>
    </div>
  )
}
