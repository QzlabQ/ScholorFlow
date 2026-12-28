import type { components } from '@/api/generated/schema'
import type { Access, Source } from './sources'
type Schema = components['schemas']
export type Task = Schema['TaskDetail']
export type Summary = Schema['TaskSummary']
export type DraftTask = Schema['CreateTask']
export type Action = 'start' | 'stop' | 'retry'
export const states = {
  queued: '待执行',
  running: '运行中',
  failed: '失败',
  retry: '等待重试',
  success: '成功',
  stopped: '已停止',
}
export const modes = { full: '全量', incremental: '增量', file: '文件导入' }
export const actions = { start: '提前执行', stop: '停止', retry: '重试' }
export const uuid = /^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i
export const time = (value: string) => new Date(value).toLocaleString('zh-CN')
export function controls(task: Task): Action[] {
  if (task.stop_requested) return []
  switch (task.state) {
    case 'queued':
      return ['start', 'stop']
    case 'running':
    case 'retry':
      return ['stop']
    case 'failed':
      return task.last_error?.retryable && task.retry_count < 3 ? ['retry', 'stop'] : ['stop']
    default:
      return []
  }
}

export function createBody(
  form: FormData,
  source: Source,
  mode: Task['mode'],
  previous?: Task,
): DraftTask {
  const field = (key: string) => String(form.get(key) ?? '').trim()
  const name = field('name')
  if (!name) throw new Error('请填写任务名称。')
  const scope: DraftTask['scope'] = {}
  for (const key of ['year_from', 'year_to'] as const) {
    if (field(key)) scope[key] = Number(field(key))
  }
  if ((scope.year_from ?? 1800) > (scope.year_to ?? 9999))
    throw new Error('起始年份不能晚于结束年份。')
  for (const key of ['record_ids', 'institution_ids'] as const) {
    if (!field(key)) continue
    const list = field(key)
      .split(/[,，\n]/)
      .map((v) => (key === 'institution_ids' ? v.trim().toLowerCase() : v.trim()))
    if (
      list.some((v) => !v || v.length > 200 || (key === 'institution_ids' && !uuid.test(v))) ||
      new Set(list).size !== list.length
    )
      throw new Error('请检查范围内编号的格式，去除重复或空项。')
    scope[key] = list
  }
  if (mode === 'full' && !Object.keys(scope).length)
    throw new Error('全量任务须限定年份、机构或来源记录。')
  if (mode === 'incremental') {
    if (!field('since')) throw new Error('请选择增量起点。')
    scope.updated_since = new Date(field('since')).toISOString()
  }
  if (mode === 'file') {
    if (!uuid.test(field('file'))) throw new Error('请填写有效的文件编号。')
    scope.import_id = field('file').toLowerCase()
  }
  return {
    name,
    source_id: source.source_id,
    config_version: source.config_version,
    mode,
    scope,
    ...(field('at') && { scheduled_at: new Date(field('at')).toISOString() }),
    ...(previous && { previous_task_id: previous.task_id }),
  }
}

export function prepareCreate(api: Access['api'], body: DraftTask) {
  const request = api.prepare('post', '/collection-tasks', { body })
  return async () => {
    if (!request.sent) {
      const path = { source_id: body.source_id }
      const {
        data: { source },
      } = await api.get('/sources/{source_id}', { path })
      if (
        source.source_id !== body.source_id ||
        !source.enabled ||
        !source.verified_at ||
        source.config_version !== body.config_version
      )
        throw new Error('来源许可或配置已变化，请重新核对来源。')
      if (body.scope.import_id) {
        const { data } = await api.get('/sources/{source_id}/imports/{import_id}', {
          path: { ...path, import_id: body.scope.import_id },
        })
        if (data.source_id !== body.source_id || data.import_id !== body.scope.import_id)
          throw new Error('文件与来源不符。')
      }
    }
    return (await request.send()).data
  }
}
export function prepareControl(api: Access['api'], task: Task, action: Action) {
  const request = api.prepare('post', `/collection-tasks/{task_id}/${action}-requests`, {
    path: { task_id: task.task_id },
    body: { expected_version: task.version },
  })
  return async () => {
    const { data } = await request.send()
    if (data.task_id !== task.task_id) throw new Error('任务回执编号不符。')
    return data
  }
}

// 列表没有原请求键。同名记录只作核对线索，不能当作创建回执。
export function creationAttempt(api: Access['api'], body: DraftTask) {
  return {
    send: prepareCreate(api, body),
    check: async () => {
      const { data } = await api.get('/collection-tasks', {
        query: { source_id: body.source_id, q: body.name, page: 1, page_size: 20 },
      })
      const rows = data.items.filter(
        (row) => row.source_id === body.source_id && row.name === body.name,
      )
      if (rows.length)
        return {
          status: 'unknown' as const,
          message:
            '发现同来源同名任务 ' +
            rows.map((row) => row.task_id).join('、') +
            '。无法确定是否为本次创建，请返回列表核对，暂勿重复创建。',
        }
      if (data.total || data.has_next || data.items.length)
        return {
          status: 'unknown' as const,
          message: '查询存在相似结果，无法确认是否已创建，请先核对任务列表。',
        }
      return {
        status: 'unknown' as const,
        message:
          '未查到同来源同名任务，创建结果仍未确认。列表可能延迟更新，请稍后核对或联系管理员，暂勿重复创建。',
      }
    },
  }
}
