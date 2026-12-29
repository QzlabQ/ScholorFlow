import { Progress } from './Progress'
import { useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Button, Card, ErrorState, Input, LoadingState, Pagination } from '@/components/ui'
import { type Access } from './sources'
import { states, time, uuid, type Task } from './tasks'
import { TaskCreation } from './TaskCreation'
import { TaskPanel } from './TaskPanel'

const cards = { today: '今日创建', running: '运行中', pending: '待处理', failed: '失败' }
type Filter = { q?: string; source_id?: string; state?: Task['state'] | 'pending' | 'today' }
export default function TasksPage(access: Access) {
  const [filter, updateFilter] = useState<Filter>({})
  const [warning, warn] = useState('')
  const [id, select] = useState('')
  const [message, report] = useState('')
  const [create, open] = useState<true | Task>()
  const client = useQueryClient()
  function set(next: Filter) {
    warn('')
    report('')
    if (JSON.stringify(next) === JSON.stringify(filter)) refresh()
    updateFilter(next)
  }
  function refresh() {
    void client.invalidateQueries({ queryKey: ['collection'] })
  }
  const stats = useQuery({
    queryKey: ['collection', 'counts', filter.source_id],
    gcTime: 0,
    retry: false,
    queryFn: async ({ signal }) =>
      (
        await access.api.get('/collection-task-counts', {
          signal,
          query: filter.source_id ? { source_id: filter.source_id } : {},
        })
      ).data,
  })
  if (create)
    return (
      <TaskCreation
        access={access}
        previous={create === true ? undefined : create}
        close={() => open(undefined)}
        created={(value) => {
          open(undefined)
          select(value)
          report('已受理任务 ' + value)
          refresh()
        }}
      />
    )
  const key = JSON.stringify(filter)
  return (
    <div className="grid gap-5">
      <div className="flex justify-between items-center">
        <p className="text-sm text-muted">
          统计按来源汇总，今日按北京时间计算。点击卡片查看对应任务。
        </p>
        <Button onClick={() => open(true)}>新建任务</Button>
      </div>
      {stats.error ? (
        <ErrorState message="无法读取任务统计" onRetry={refresh} />
      ) : (
        <div className="grid grid-cols-2 gap-3 xl:grid-cols-4">
          {(Object.keys(cards) as Array<keyof typeof cards>).map((k) => (
            <button
              type="button"
              key={k}
              aria-pressed={filter.state === k}
              className="rounded-lg border border-line bg-surface p-4 text-left hover:border-primary aria-pressed:border-primary"
              onClick={() =>
                set({ state: k, ...(filter.source_id && { source_id: filter.source_id }) })
              }
            >
              <span className="text-muted">{cards[k]}</span>
              <strong className="block text-2xl">{stats.data?.[k] ?? '—'}</strong>
            </button>
          ))}
        </div>
      )}
      <Card title="采集任务列表">
        <form
          key={'filter-' + key}
          className="flex flex-wrap items-end gap-3 mb-4"
          onSubmit={(e) => {
            e.preventDefault()
            const form = new FormData(e.currentTarget)
            const source_id = String(form.get('source')).trim().toLowerCase()
            const state = String(form.get('state')) as Filter['state'] | ''
            const q = String(form.get('q')).trim()
            if (source_id && !uuid.test(source_id)) {
              warn('请输入完整的来源编号。')
              return
            }
            if (q && state === 'today') {
              warn('今日统计仅按来源筛选，请清空关键词或选择其他状态。')
              return
            }
            warn('')
            set({ ...(q && { q }), ...(source_id && { source_id }), ...(state && { state }) })
          }}
        >
          <Input label="名称、来源或任务编号" name="q" defaultValue={filter.q} maxLength={200} />
          <Input label="来源编号" name="source" defaultValue={filter.source_id} />
          <label>
            状态
            <select
              name="state"
              defaultValue={filter.state ?? ''}
              className="block rounded border border-line p-2"
            >
              <option value="">全部</option>
              {Object.entries({ ...states, today: '今日创建', pending: '待处理' }).map(([k, v]) => (
                <option key={k} value={k}>
                  {v}
                </option>
              ))}
            </select>
          </label>
          <Button type="submit">应用筛选</Button>
          <Button variant="secondary" onClick={refresh}>
            刷新
          </Button>
        </form>
        {warning && <p role="alert">{warning}</p>}
        {message && (
          <p role="status" className="text-primary wrap-anywhere">
            {message}
          </p>
        )}
        {filter.state === 'pending' ? (
          (['queued', 'retry'] as const).map((state) => (
            <div key={key + state}>
              <h3 className="mt-4 font-bold">{states[state]}</h3>
              <List access={access} filter={{ ...filter, state }} select={select} />
            </div>
          ))
        ) : filter.state === 'today' && !stats.data ? (
          <p>请先核对今日统计。</p>
        ) : (
          <List
            key={key}
            access={access}
            filter={filter}
            select={select}
            limit={filter.state === 'today' ? stats.data?.today : undefined}
          />
        )}
      </Card>
      {id && (
        <TaskPanel
          key={id}
          access={access}
          id={id}
          close={() => {
            select('')
            refresh()
          }}
          repeat={open}
        />
      )}
    </div>
  )
}

function List({
  access,
  filter,
  select,
  limit,
}: {
  access: Access
  filter: Filter
  select: (id: string) => void
  limit?: number | undefined
}) {
  const [page, go] = useState(1)
  const { state, ...query } = filter
  const { data, error, refetch } = useQuery({
    queryKey: ['collection', 'list', filter, page],
    retry: false,
    gcTime: 0,
    queryFn: async ({ signal }) =>
      (
        await access.api.get('/collection-tasks', {
          signal,
          query: {
            ...query,
            page,
            page_size: 20,
            ...(state && state !== 'pending' && state !== 'today' && { state }),
          },
        })
      ).data,
  })
  if (error) return <ErrorState message="无法查询任务列表" onRetry={() => void refetch()} />
  if (!data) return <LoadingState label="正在读取任务" />
  // 列表按创建时间倒序，今日任务是同一来源下的前 N 项。
  const total = Math.min(limit ?? data.total, data.total)
  const items = data.items.slice(0, Math.max(0, total - (page - 1) * 20))
  return (
    <>
      {!items.length ? (
        <p className="py-5 text-muted">当前页没有任务。</p>
      ) : (
        <ul className="divide-y divide-line">
          {items.map((row) => (
            <li
              key={row.task_id}
              className="flex flex-wrap justify-between gap-3 items-center py-4 wrap-anywhere"
            >
              <div>
                <strong>{row.name}</strong> · {states[row.state]}{' '}
                {row.stop_requested && ' · 已请求停止'}
                <p className="text-sm text-muted">
                  {row.task_id} · 计划 {time(row.scheduled_at)}
                </p>
                <Progress counts={row.counts} />
              </div>
              <Button variant="secondary" onClick={() => select(row.task_id)}>
                查看进度
              </Button>
            </li>
          ))}
        </ul>
      )}
      <Pagination page={page} pageCount={Math.max(page, Math.ceil(total / 20))} onPageChange={go} />
    </>
  )
}
