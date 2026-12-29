import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Button, ConfirmDialog, ErrorState, LoadingState } from '@/components/ui'
import { type Access } from './sources'
import {
  states,
  modes,
  actions,
  controls,
  prepareControl,
  time,
  type Action,
  type Task,
} from './tasks'
import { Progress } from './Progress'
import { Batches } from './Batches'
import { useTaskWrite } from './useTaskWrite'

type Props = { access: Access; id: string; close: () => void; repeat: (task: Task) => void }
const stages = {
  fetch: '读取',
  store: '保存原件',
  normalize: '清洗',
  persist: '写入正式资料',
  index: '索引同步',
}
export function TaskPanel({ access, id, close, repeat }: Props) {
  const dialog = useRef<HTMLDialogElement>(null)
  useEffect(() => {
    const node = dialog.current!
    node.showModal()
    return () => node.close()
  }, [])
  const client = useQueryClient()
  const [confirm, ask] = useState<{ task: Task; action: Action }>()
  const [notice, report] = useState('')
  const [paused, pause] = useState(false)
  const { data, error, refetch, isFetching } = useQuery<{ data: Task; retryAfter: number | null }>({
    queryKey: ['task', id],
    gcTime: 0,
    retry: false,
    refetchOnWindowFocus: false,
    refetchInterval: (query) => {
      const result = query.state.data
      return !result ||
        query.state.error ||
        paused ||
        confirm ||
        ['success', 'stopped'].includes(result.data.state)
        ? false
        : Math.max(1, result.retryAfter ?? 5) * 1000
    },
    queryFn: async ({ signal }) => {
      const result = await access.api.get('/collection-tasks/{task_id}', {
        path: { task_id: id },
        signal,
      })
      if (result.data.task_id !== id) throw new Error('任务编号不匹配')
      return result
    },
  })
  const task = data?.data
  useEffect(() => {
    if (task) void client.invalidateQueries({ queryKey: ['collection'] })
  }, [client, task])
  function refresh() {
    void refetch()
    void client.invalidateQueries({ queryKey: ['batches', id] })
  }
  const write = useTaskWrite(
    access,
    (r) => {
      report('请求已受理 · 版本 ' + r.version + '，请核对任务最新状态。')
      refresh()
    },
    refresh,
  )
  const locked = write.busy || !!write.retry
  return (
    <dialog
      aria-label="任务进度"
      ref={dialog}
      onCancel={(e) => {
        e.preventDefault()
        if (!write.busy) close()
      }}
      className="ml-auto h-dvh max-h-dvh w-full max-w-2xl bg-surface p-6 text-ink backdrop:bg-black/40"
    >
      <div className="flex items-center justify-between mb-5">
        <h2 className="text-lg font-bold">任务进度</h2>
        <Button variant="secondary" disabled={write.busy} onClick={close}>
          关闭详情
        </Button>
      </div>
      <p className="text-sm text-muted wrap-anywhere">任务编号 {id}</p>
      {notice && <p role="status">{notice}</p>}
      {write.error && (
        <p role="alert" className="text-danger">
          {write.error}
        </p>
      )}
      {write.retry && (
        <Button onClick={write.retry} disabled={write.busy}>
          {write.canRetry ? '重试原请求' : '重新核对结果'}
        </Button>
      )}
      {error ? (
        <ErrorState message="无法核对任务进度" onRetry={refresh} />
      ) : !task ? (
        <LoadingState label="正在读取任务" />
      ) : (
        <div className="grid gap-4 wrap-anywhere mt-4">
          <div className="bg-primary-soft p-4 rounded">
            <h3 className="font-bold">
              {task.name} · {states[task.state]}
            </h3>
            <p>
              计划 {time(task.scheduled_at)} · 已重试 {task.retry_count} 次
            </p>
            {task.next_run_at && <p>下次可执行时间 {time(task.next_run_at)}</p>}
            {task.stop_requested && <p>已请求停止，等待当前批次保存完成。</p>}
            <Progress counts={task.counts} />
            {task.last_error && (
              <p className="mt-2 text-danger">
                最近失败 · {stages[task.last_error.stage]} · {task.last_error.code} ·{' '}
                {task.last_error.message} · {time(task.last_error.occurred_at)}
              </p>
            )}
          </div>
          <div className="flex gap-2 flex-wrap">
            <Button variant="secondary" disabled={isFetching || write.busy} onClick={refresh}>
              刷新进度
            </Button>
            {controls(task).map((action) => (
              <Button
                key={action}
                variant={action === 'stop' ? 'danger' : 'primary'}
                disabled={locked || isFetching}
                aria-haspopup="dialog"
                onClick={(event) => {
                  event.currentTarget.focus()
                  ask({ task, action })
                }}
              >
                {actions[action]}
              </Button>
            ))}
            {['success', 'stopped'].includes(task.state) && (
              <Button disabled={locked} onClick={() => repeat(task)}>
                以此任务新建
              </Button>
            )}
          </div>
          <div className="text-sm grid gap-1">
            <p>
              来源 {task.source_id} · 配置 {task.config_version} · 任务版本 {task.version}
            </p>
            <p>
              {modes[task.mode]} · 创建 {time(task.created_at)} · 更新 {time(task.updated_at)}
            </p>
            {task.previous_task_id && <p>原任务 {task.previous_task_id}</p>}
            <p>
              范围 {task.scope.year_from ?? '不限'} 至 {task.scope.year_to ?? '不限'} 年
            </p>
            {task.scope.updated_since && <p>增量起点 {time(task.scope.updated_since)}</p>}
            {task.scope.import_id && <p>导入文件 {task.scope.import_id}</p>}
            {task.scope.institution_ids && <p>机构 {task.scope.institution_ids.join('、')}</p>}
            {task.scope.record_ids && <p>记录 {task.scope.record_ids.join('、')}</p>}
            <p>上次保存位置 {task.checkpoint_label ?? '暂无'}</p>
          </div>
          <Batches api={access.api} id={id} last={task.last_batch_id} />
        </div>
      )}
      <ConfirmDialog
        open={!!confirm}
        title={confirm ? '确认' + actions[confirm.action] : ''}
        description={
          confirm
            ? confirm.task.name +
              ' · 版本 ' +
              confirm.task.version +
              '。' +
              {
                start: '仅提前可领取时间，仍须遵守来源限制。',
                stop: '保留已保存的进度，正在写入的批次结束后停止。',
                retry: '沿用现有进度，与自动重试共用次数。',
              }[confirm.action]
            : ''
        }
        confirmLabel="确认提交"
        onCancel={() => ask(undefined)}
        onConfirm={() => {
          if (!confirm) return
          ask(undefined)
          report('')
          if (task?.version !== confirm.task.version || !controls(task).includes(confirm.action)) {
            report('任务状态已变化，请重新核对。')
            return
          }
          pause(true)
          void write
            .run({
              send: prepareControl(access.api, confirm.task, confirm.action),
              check: async () => {
                const result = await refetch()
                const latest = result.data?.data
                if (result.error || !latest) throw new Error('无法读取任务')
                if (
                  latest.version !== confirm.task.version ||
                  latest.state !== confirm.task.state ||
                  latest.stop_requested !== confirm.task.stop_requested ||
                  !controls(latest).includes(confirm.action)
                ) {
                  return {
                    status: 'changed',
                    message: '任务状态或版本已变化，已更新进度，原请求不会重发。',
                  }
                }
                return {
                  status: 'unchanged',
                  message: '任务状态和版本未变化，可沿用原请求键重试。',
                }
              },
            })
            .finally(() => pause(false))
        }}
      />
    </dialog>
  )
}
