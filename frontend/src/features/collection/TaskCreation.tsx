import { useQuery } from '@tanstack/react-query'
import { useState } from 'react'
import { Button, Card, Input, Pagination, ErrorState } from '@/components/ui'
import { useSources, type Access } from './sources'
import { createBody, modes, creationAttempt, type Task } from './tasks'
import { useTaskWrite } from './useTaskWrite'

export function TaskCreation({
  access,
  previous,
  close,
  created,
}: {
  access: Access
  previous?: Task | undefined
  close: () => void
  created: (id: string) => void
}) {
  const [page, go] = useState(1)
  const [mode, setMode] = useState<Task['mode']>(previous?.mode ?? 'full')
  const [chosen, select] = useState('')
  const { data, error, refetch } = useSources(access.api, 'enabled', page)
  const [warning, warn] = useState('')
  const write = useTaskWrite(access, (result) => created(result.task_id))
  const locked = write.busy || !!write.retry
  const scope = previous?.scope
  const original = useQuery({
    queryKey: ['repeat-source', previous?.source_id],
    enabled: !!previous,
    retry: false,
    gcTime: 0,
    queryFn: async ({ signal }) => {
      if (!previous) throw new Error()
      const {
        data: { source },
      } = await access.api.get('/sources/{source_id}', {
        path: { source_id: previous.source_id },
        signal,
      })
      if (source.source_id !== previous.source_id || !source.enabled || !source.verified_at)
        throw new Error()
      return source
    },
  })
  const source = previous
    ? original.data
    : data?.items.find((s) => s.source_id === chosen && s.enabled && s.verified_at)
  return (
    <Card title="新建采集任务">
      <form
        className="grid gap-4"
        onSubmit={(e) => {
          e.preventDefault()
          if (!source || locked) return
          warn('')
          try {
            const body = createBody(new FormData(e.currentTarget), source, mode, previous)
            void write.run(creationAttempt(access.api, body))
          } catch (err) {
            warn(err instanceof Error ? err.message : '请核对任务参数。')
          }
        }}
      >
        <div>
          <Button
            disabled={locked}
            variant="secondary"
            onClick={() => {
              select('')
              warn('')
              if (previous) void original.refetch()
              else void refetch()
            }}
          >
            刷新来源许可
          </Button>
        </div>
        <fieldset className="grid gap-4 md:grid-cols-2" disabled={locked}>
          <Input
            label="任务名称"
            name="name"
            required
            maxLength={200}
            defaultValue={previous?.name}
          />
          <Input
            label="计划执行时间"
            name="at"
            type="datetime-local"
            hint="留空则尽快执行，按本地时间填写。"
          />
          {previous ? (
            <p>
              沿用来源 {previous.source_id} · 原任务 {previous.task_id}
            </p>
          ) : (
            <label>
              获准来源
              <select
                className="block w-full rounded border border-line p-2"
                required
                value={chosen}
                onChange={(e) => select(e.target.value)}
              >
                <option value="">请选择已核验来源</option>
                {data?.items
                  .filter((s) => s.enabled && s.verified_at)
                  .map((s) => (
                    <option key={s.source_id} value={s.source_id}>
                      {s.source_name} · {s.source_id}
                    </option>
                  ))}
              </select>
            </label>
          )}
          <label>
            读取模式
            <select
              className="block w-full rounded border border-line p-2"
              value={mode}
              onChange={(e) => setMode(e.target.value as Task['mode'])}
            >
              {Object.entries(modes).map(([k, v]) => (
                <option value={k} key={k}>
                  {v}
                </option>
              ))}
            </select>
          </label>
          {!previous && error && (
            <ErrorState message="来源读取失败" onRetry={() => void refetch()} />
          )}
          {previous && original.error && (
            <ErrorState
              message="原来源不可用，请核实许可。"
              onRetry={() => void original.refetch()}
            />
          )}
          {!previous && data && data.total > 20 && (
            <Pagination
              page={page}
              pageCount={Math.ceil(data.total / 20)}
              onPageChange={(n) => {
                go(n)
                select('')
              }}
            />
          )}
          {source && (
            <p className="md:col-span-2 text-sm text-muted wrap-anywhere">
              {source.source_name} · 配置 {source.config_version} · {source.license_note}
            </p>
          )}
          {mode === 'file' && (
            <Input label="文件编号" name="file" required defaultValue={scope?.import_id} />
          )}
          {mode === 'incremental' && (
            <Input label="增量起点" name="since" type="datetime-local" required />
          )}
          <Input
            label="起始年份"
            type="number"
            name="year_from"
            min={1800}
            max={9999}
            defaultValue={scope?.year_from}
          />
          <Input
            label="结束年份"
            type="number"
            name="year_to"
            min={1800}
            max={9999}
            defaultValue={scope?.year_to}
          />
          <Input
            label="机构编号"
            name="institution_ids"
            hint="多个编号用逗号分隔。"
            defaultValue={scope?.institution_ids?.join(',')}
          />
          <Input
            label="来源记录编号"
            name="record_ids"
            hint="多个编号用逗号分隔。"
            defaultValue={scope?.record_ids?.join(',')}
          />
        </fieldset>
        {(warning || write.error) && (
          <p className="text-danger" role="alert">
            {warning || write.error}
          </p>
        )}
        <div className="flex gap-2">
          {write.retry ? (
            <Button onClick={write.retry} disabled={write.busy}>
              {write.canRetry ? '重试原请求' : '重新核对结果'}
            </Button>
          ) : (
            <Button type="submit" disabled={!source || locked}>
              创建任务
            </Button>
          )}
          <Button variant="secondary" onClick={close} disabled={write.busy}>
            取消
          </Button>
        </div>
      </form>
    </Card>
  )
}
