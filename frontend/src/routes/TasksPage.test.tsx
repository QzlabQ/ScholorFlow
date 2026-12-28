import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createMockFetch } from '@/api/mock'
import type { components } from '@/api/generated/schema'
import { AppRoutes } from './AppRoutes'

const source: components['schemas']['SourceConfig'] = {
  source_id: '00000000-0000-4000-8000-000000000123',
  config_version: 'v1',
  source_name: '学校目录',
  endpoint: '文件导入，学校目录',
  license_note: '公开元数据',
  enabled: true,
  min_interval_ms: 1500,
  verified_at: '2026-01-01T02:00:00Z',
}
const importId = '00000000-0000-4000-8000-000000000456'
const receipt = { source_id: source.source_id, import_id: importId, size_bytes: 4 }
const base = '/api/v1/sources'
const path = base + '/' + source.source_id

type ResponseSpec = { status?: number; body: object; location?: string }
function open(role: string, serve?: (url: URL, init: RequestInit) => ResponseSpec | undefined) {
  const mock = createMockFetch('success')
  vi.stubEnv('VITE_API_MOCK', undefined)
  vi.stubGlobal('fetch', async (input: string, init: RequestInit) => {
    if (input.startsWith('/api/v1/sessions/')) {
      const response = await mock(input, init)
      if (!input.endsWith('/current')) return response
      const session = await response.json()
      session.account.roles = [role]
      return Response.json(session, { headers: response.headers })
    }
    const url = new URL(input, 'https://example.invalid')
    const request_id = new Headers(init.headers).get('X-Request-Id')!
    const spec = serve?.(url, init)
    const body =
      spec?.body ??
      (url.pathname === base
        ? { items: [source], page: 1, page_size: 20, total: 1, has_next: false }
        : { source })
    return Response.json(
      { ...body, request_id, schema_version: '1.0' },
      {
        status: spec?.status ?? 200,
        headers: {
          'X-Request-Id': request_id,
          'X-Schema-Version': '1.0',
          'Cache-Control': 'no-store',
          ...(spec?.location && { Location: spec.location, 'Retry-After': '5' }),
        },
      },
    )
  })
  render(
    <MemoryRouter initialEntries={['/admin/tasks']}>
      <AppRoutes />
    </MemoryRouter>,
  )
}
const proto = HTMLDialogElement.prototype
const { showModal, close } = proto
beforeEach(() => {
  proto.showModal = function () {
    this.open = true
  }
  proto.close = function () {
    this.open = false
  }
})
afterEach(() => {
  cleanup()
  proto.showModal = showModal
  proto.close = close
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})
function click(name: string) {
  fireEvent.click(screen.getByRole('button', { name }))
}
function fill(label: string, value: string) {
  fireEvent.change(screen.getByLabelText(label), { target: { value } })
}
const id = crypto.randomUUID()
const batch = crypto.randomUUID()
const record = crypto.randomUUID()
const date = '2026-12-28T00:00:00Z'
const root = '/api/v1/collection-tasks'
const location = root + '/' + id
const counts = {
  processed_count: 180,
  accepted_count: 180,
  rejected_count: 0,
  duplicate_count: 0,
  held_count: 0,
  warning_count: 0,
  error_count: 0,
  review_pending: 2,
  sync_pending: 3,
}
const page = (items: object[]) => ({
  items,
  page: 1,
  page_size: 20,
  total: items.length,
  has_next: false,
})
function setup(state = 'queued', scenario = 'normal', role = 'collector') {
  const writes: { url: string; body: unknown; key: string | null }[] = []
  const task = {
    task_id: id,
    state,
    version: 7,
    stop_requested: false,
    retry_count: scenario === 'exhausted' ? 3 : 0,
    updated_at: date,
  }
  const row = { ...task, name: '论文采集', source_id: source.source_id, counts, scheduled_at: date }
  const detail = {
    ...row,
    config_version: 'v1',
    mode: 'full',
    scope: { year_from: 2020 },
    created_at: date,
    ...(state === 'retry' && { next_run_at: date }),
    ...(state === 'stopped' && { finished_at: date }),
    ...(state === 'failed' && {
      last_error: {
        stage: 'index',
        code: 'INDEX_SYNC_FAILED',
        message: '等待同步',
        retryable: true,
        occurred_at: date,
      },
    }),
  }
  open(role, (url, init) => {
    const route = url.pathname
    if (init.method === 'POST') {
      writes.push({
        url: route,
        body: JSON.parse(String(init.body)),
        key: new Headers(init.headers).get('Idempotency-Key'),
      })
      if (writes.length === 1 && ['network', 'committed', 'offline'].includes(scenario)) {
        if (scenario === 'committed') {
          detail.version = 8
          detail.stop_requested = true
        }
        throw new TypeError()
      }
      if (scenario === 'conflict') {
        detail.version = 8
        detail.stop_requested = true
        return {
          status: 409,
          body: { code: 'CONFLICT', message: '任务已变化', current_version: 8 },
        }
      }
      return { body: task, status: 202, location }
    }
    if (route === path && scenario === 'changed')
      return { body: { source: { ...source, config_version: 'v2' } } }
    if (route === path + '/imports/' + importId)
      return {
        body: { ...receipt, ...(scenario === 'wrong' && { source_id: crypto.randomUUID() }) },
      }
    if (route === '/api/v1/collection-task-counts')
      return { body: { today: 1, running: 0, pending: 1, failed: 0, updated_at: date } }
    if (route === root && url.searchParams.has('q') && scenario === 'network')
      return { body: page([]) }
    if (route === location && writes.length && scenario === 'offline') throw new TypeError()
    if (route === root) return { body: page([row]) }
    if (route === location) return { body: detail }
    if (route === location + '/batches')
      return {
        body: page([{ task_id: id, batch_id: batch, batch_no: 1, counts, committed_at: date }]),
      }
    if (route.endsWith('/entries'))
      return {
        body: {
          ...page([
            {
              row_no: 1,
              result: 'accepted',
              rule_version: 'v1',
              record_id: record,
              warnings: [],
              errors: [],
            },
          ]),
          task_id: id,
          batch_id: batch,
        },
      }
    if (route.endsWith('/' + record))
      return {
        body: {
          record_id: record,
          source_id: source.source_id,
          source_url: 'https://example.org/data',
          collected_at: date,
          last_seen_at: date,
          license_note: '许可示例',
          digest: 'a'.repeat(64),
          batch_ids: [scenario === 'mismatch' ? id : batch],
        },
      }
  })
  return writes
}
async function panel() {
  fireEvent.click(await screen.findByText('查看进度'))
  await screen.findByText('批次明细')
}
async function creation() {
  fireEvent.click(await screen.findByText('新建任务'))
  await screen.findByRole('option', { name: /学校目录/ })
  fill('任务名称', '论文采集')
  fill('获准来源', source.source_id)
}
it('普通用户无权打开采集任务', async () => {
  setup('queued', 'normal', 'researcher')
  await screen.findByText('当前账号无权访问此页面')
})
it('全量任务要求范围，创建回执丢失且列表为空时仅可核对', async () => {
  const writes = setup('queued', 'network')
  await creation()
  click('创建任务')
  await screen.findByText(/全量任务须限定/)
  expect(writes).toHaveLength(0)
  fill('起始年份', '2020')
  click('创建任务')
  await screen.findByText(/未查到同来源同名任务/)
  expect(screen.queryByText('重试原请求')).toBeNull()
  click('重新核对结果')
  await screen.findByText(/未查到同来源同名任务/)
  expect(screen.queryByText('重试原请求')).toBeNull()
  expect(writes[0]?.body).toEqual({
    name: '论文采集',
    mode: 'full',
    source_id: source.source_id,
    config_version: 'v1',
    scope: { year_from: 2020 },
  })
  expect(writes[0]?.key).toBeTruthy()
  expect(writes).toHaveLength(1)
})
it('来源配置变化后阻止创建', async () => {
  const writes = setup('queued', 'changed')
  await creation()
  fill('起始年份', '2020')
  click('创建任务')
  await screen.findByText(/来源许可或配置已变化/)
  expect(writes).toHaveLength(0)
})
it('文件不属于当前来源时不创建任务', async () => {
  const writes = setup('queued', 'wrong')
  await creation()
  fill('读取模式', 'file')
  fill('文件编号', importId)
  click('创建任务')
  await screen.findByText('文件与来源不符。')
  expect(writes).toHaveLength(0)
})
it.each([
  ['queued', '提前执行', 'start'],
  ['running', '停止', 'stop'],
  ['failed', '重试', 'retry'],
])('%s 只在确认后提交带版本的控制请求', async (state, label, action) => {
  const writes = setup(state)
  await panel()
  click(label!)
  expect(writes).toHaveLength(0)
  click('确认提交')
  await screen.findByText(/请求已受理/)
  expect(writes[0]?.url).toBe(location + '/' + action + '-requests')
  expect(writes[0]?.body).toEqual({ expected_version: 7 })
})
it('运行中遇到版本冲突后读取实际停止请求', async () => {
  const writes = setup('running', 'conflict')
  await panel()
  click('停止')
  click('确认提交')
  await screen.findByText(/等待当前批次保存完成/)
  expect(screen.queryByRole('button', { name: '停止' })).toBeNull()
  expect(writes).toHaveLength(1)
})
it('T-11 索引失败保留进度，重试耗尽后不提供重试，按批次查看原件', async () => {
  setup('failed', 'exhausted')
  await panel()
  expect(screen.getAllByText(/已处理 180/).length).toBeGreaterThan(1)
  expect(screen.getAllByText(/尚未同步 3 项/).length).toBeGreaterThan(1)
  expect(screen.queryByRole('button', { name: '重试' })).toBeNull()
  click('批次明细')
  fireEvent.click(await screen.findByText('查看原件摘要'))
  await screen.findByText('许可 许可示例')
})
it('等待重试不可提前执行，原件批次不符时隐藏摘要', async () => {
  setup('retry', 'mismatch')
  await panel()
  expect(screen.queryByText('提前执行')).toBeNull()
  expect(screen.getByText(/下次可执行时间/)).toBeTruthy()
  click('批次明细')
  fireEvent.click(await screen.findByText('查看原件摘要'))
  await screen.findByText(/原件不可用/)
  expect(screen.queryByText(/许可示例/)).toBeNull()
})

it('管理员创建增量任务时携带带时区的起点', async () => {
  const writes = setup('queued', 'normal', 'admin')
  await creation()
  fill('读取模式', 'incremental')
  fill('增量起点', '2026-01-01T12:30')
  click('创建任务')
  await screen.findByText('已受理任务 ' + id)
  expect(writes[0]?.body).toMatchObject({
    mode: 'incremental',
    scope: { updated_since: new Date('2026-01-01T12:30').toISOString() },
  })
})
it('已停止任务不能直接重试，再运行时保留原任务编号', async () => {
  const writes = setup('stopped')
  await panel()
  expect(screen.queryByRole('button', { name: '重试' })).toBeNull()
  click('以此任务新建')
  await screen.findByText(/配置 v1 · 公开元数据/)
  click('创建任务')
  await screen.findByText('已受理任务 ' + id)
  expect(writes[0]?.body).toMatchObject({ source_id: source.source_id, previous_task_id: id })
})
it('待处理卡片同时读取排队和重试状态，刷新保留来源筛选', async () => {
  const queries: URL[] = []
  open('collector', (url) => {
    if (url.pathname === root) {
      queries.push(url)
      return { body: page([]) }
    }
    if (url.pathname === '/api/v1/collection-task-counts')
      return { body: { today: 1, running: 0, pending: 1, failed: 0, updated_at: date } }
  })
  await screen.findByLabelText('来源编号')
  fill('来源编号', source.source_id)
  click('应用筛选')
  fireEvent.click(await screen.findByText('待处理', { selector: 'span' }))
  await screen.findAllByText('当前页没有任务。')
  click('刷新')
  expect(screen.getByLabelText('来源编号')).toHaveProperty('value', source.source_id)
  const states = queries
    .filter((url) => url.searchParams.get('source_id') === source.source_id)
    .map((url) => url.searchParams.get('state'))
  expect(states).toContain('queued')
  expect(states).toContain('retry')
})

it('停止已受理但响应丢失，重新读取实际结果并清除旧请求', async () => {
  const writes = setup('running', 'committed')
  await panel()
  click('停止')
  click('确认提交')
  await screen.findByText(/等待当前批次保存完成/)
  expect(screen.queryByText('重试原请求')).toBeNull()
  expect(writes).toHaveLength(1)
})
it('响应丢失且核对失败时只允许再查结果', async () => {
  const writes = setup('running', 'offline')
  await panel()
  click('停止')
  click('确认提交')
  await screen.findByText('重新核对结果')
  expect(screen.queryByText('重试原请求')).toBeNull()
  expect(writes).toHaveLength(1)
})
it('确认版本和状态未变化后才能用同一个请求键重试停止', async () => {
  const writes = setup('running', 'network')
  await panel()
  click('停止')
  click('确认提交')
  await screen.findByText(/任务状态和版本未变化/)
  click('重试原请求')
  await screen.findByText(/请求已受理/)
  expect(writes[0]?.key).toBeTruthy()
  expect(writes[1]).toEqual(writes[0])
})
it('创建回执丢失且发现同名任务时列出编号，不猜测是否为同一任务', async () => {
  const writes = setup('queued', 'committed')
  await creation()
  fill('起始年份', '2020')
  click('创建任务')
  const warning = await screen.findByText(/发现同来源同名任务/)
  expect(warning.textContent).toContain(id)
  expect(screen.queryByText('重试原请求')).toBeNull()
  expect(writes).toHaveLength(1)
})
