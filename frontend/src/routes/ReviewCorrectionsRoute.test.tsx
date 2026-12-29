import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createMockFetch } from '@/api/mock'
import { AppRoutes } from './AppRoutes'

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
  Object.assign(proto, { showModal, close })
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})
const id = crypto.randomUUID()
const ref = crypto.randomUUID()
const date = new Date().toISOString()
const evidence = 'https://example.org/evidence'
const reason = '核对机构名称'
const draft = {
  expected_version: 4,
  reason,
  changes: [{ property: 'name', new_value: '新名称', evidence_url: evidence }],
}
function open(scenario = 'normal') {
  const mock = createMockFetch('success')
  const detail = {
    correction_id: id,
    target_id: '00000000-0000-4000-8000-000000000021',
    target_type: 'institution',
    expected_version: scenario === 'old' ? 3 : 4,
    state: scenario === 'new' ? 'submitted' : 'processing',
    issue_type: 'metadata',
    created_at: date,
  }
  const revision = { resolution_ref: ref, correction_id: id, expected_version: 4, created_at: date }
  const writes: unknown[] = []
  const keys: (string | null)[] = []
  const queries: string[] = []
  vi.stubEnv('VITE_API_MOCK', undefined)
  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    if (url === '/api/v1/sessions/current' && scenario !== 'denied') {
      const response = await mock(url, init)
      const body = await response.json()
      body.account.roles = [scenario === 'reviewer' ? 'reviewer' : 'admin']
      return Response.json(body, { headers: response.headers })
    }
    if (!url.startsWith('/api/v1/corrections')) return mock(url, init)
    const request_id = new Headers(init?.headers).get('X-Request-Id')!
    function reply(body: object, status = 200) {
      return Response.json(
        { request_id, schema_version: '1.0', ...body },
        {
          status,
          headers: {
            'X-Request-Id': request_id,
            'X-Schema-Version': '1.0',
            'Cache-Control': 'no-store',
            ...(status === 201 && { Location: url + '/' + ref }),
          },
        },
      )
    }
    if (url.includes('?')) {
      queries.push(url)
      return reply({
        page: 1,
        page_size: 20,
        total: 1,
        has_next: false,
        items: [{ ...detail, receipt_no: crypto.randomUUID() }],
      })
    }
    if (url.endsWith(ref))
      return reply({
        revision: {
          ...revision,
          ...(scenario === 'wrong' && { correction_id: crypto.randomUUID() }),
        },
        proposed: draft,
      })
    if (init?.method === 'POST') {
      const body = JSON.parse(String(init.body))
      writes.push(body)
      keys.push(new Headers(init.headers).get('Idempotency-Key'))
      if (writes.length === 1) {
        if (scenario === 'committed') detail.state = body.decision
        if (scenario === 'changed') detail.expected_version++
        if (scenario === 'server-error') {
          detail.state = body.decision
          return reply({ code: 'INTERNAL_ERROR', message: '服务异常' }, 500)
        }
        if (['retry', 'committed', 'changed', 'offline'].includes(scenario)) throw new TypeError()
      }
      if (scenario === 'conflict')
        return reply({ code: 'CONFLICT', message: '版本冲突', current_version: 5 }, 409)
      if (url.endsWith('/revisions')) return reply(revision, 201)
      detail.state = body.decision
    }
    if (init?.method === 'GET') {
      queries.push(url)
      if (scenario === 'offline' && writes.length) throw new TypeError()
    }
    return reply({ ...detail, evidence_url: evidence, reason: '原始申请说明' })
  })
  render(
    <MemoryRouter initialEntries={['/admin/corrections']}>
      <AppRoutes />
    </MemoryRouter>,
  )
  return { writes, keys, queries }
}
const click = (name: string) => fireEvent.click(screen.getByRole('button', { name }))
const fill = (label: string, value: string) =>
  fireEvent.change(screen.getByLabelText(label), { target: { value } })
async function select(scenario?: string) {
  const result = open(scenario)
  fireEvent.click(await screen.findByRole('button', { name: '查看申请' }))
  await screen.findByText('当前版本 4')
  return result
}
function submit(name: string) {
  click(name)
  click('确认提交')
}
function edit() {
  fill('办理意见', reason)
  fireEvent.click(screen.getByLabelText('修订名称'))
  fill('名称新值', '新名称')
}
it('普通账号不能读取办理队列', async () => {
  const { queries } = open('denied')
  await screen.findByText('当前账号无权访问此页面')
  expect(queries).toEqual([])
})
it('请求管理员队列，先受理再驳回，驳回不引用草案', async () => {
  const { queries, writes } = await select('new')
  expect(queries[0]).toContain('reporter_only=false')
  expect(screen.queryByText('驳回')).toBeNull()
  fill('办理意见', '受理申请')
  submit('受理')
  await screen.findByText('原始申请 · 处理中')
  await screen.findByText('当前版本 4')
  fill('办理意见', '证据不足')
  submit('驳回')
  await screen.findByText('原始申请 · 已驳回')
  expect(writes).toEqual([
    {
      expected_state: 'submitted',
      expected_version: 4,
      decision: 'processing',
      reason: '受理申请',
    },
    { expected_state: 'processing', expected_version: 4, decision: 'rejected', reason: '证据不足' },
  ])
})
it('保存后核对服务端草案，再按编号人工采纳', async () => {
  const { writes } = await select()
  edit()
  submit('保存修订草案')
  await screen.findByText('已存草案 · 版本 4')
  expect(writes).toEqual([draft])
  submit('采纳')
  await screen.findByText('原始申请 · 已采纳')
  expect(writes[1]).toEqual({
    expected_state: 'processing',
    expected_version: 4,
    decision: 'accepted',
    resolution_ref: ref,
    reason,
  })
})
it('版本冲突保留草案和意见，不自动覆盖', async () => {
  const { writes } = await select('conflict')
  edit()
  submit('保存修订草案')
  await screen.findByText(/已保留修改意见/)
  click('重新核对状态与版本')
  expect(screen.getByLabelText('名称新值')).toHaveProperty('value', '新名称')
  expect(screen.getByLabelText('办理意见')).toHaveProperty('value', reason)
  expect(writes).toHaveLength(1)
})
it('正式记录版本已改变时禁止办理', async () => {
  await select('old')
  expect(screen.getByText(/目标已变更/)).toBeTruthy()
  expect(screen.getByLabelText('办理意见').matches(':disabled')).toBe(true)
})
it('不可采纳另一份申请的修订', async () => {
  await select('wrong')
  fill('修订编号', ref)
  click('读取草案')
  await screen.findByText(/草案读取失败/)
  expect(screen.queryByText('采纳')).toBeNull()
})
it('网络中断后使用原键重试', async () => {
  const { keys } = await select('retry')
  fill('办理意见', reason)
  submit('驳回')
  fireEvent.click(await screen.findByText('重试原请求'))
  await screen.findByText('原始申请 · 已驳回')
  expect(keys[0]).toBeTruthy()
  expect(keys).toEqual([keys[0], keys[0]])
})

it.each(['committed', 'server-error'])(
  '决定生效但响应丢失时展示实际决定并停止重试 %s',
  async (scenario) => {
    const { writes } = await select(scenario)
    fill('办理意见', reason)
    submit('驳回')
    await screen.findByText('原始申请 · 已驳回')
    expect(screen.queryByText('重试原请求')).toBeNull()
    expect(writes).toHaveLength(1)
  },
)
it('断网无法核对时禁止再次写入', async () => {
  const { writes } = await select('offline')
  fill('办理意见', reason)
  submit('驳回')
  await screen.findByText('再次核对办理结果')
  expect(screen.queryByText('重试原请求')).toBeNull()
  expect(writes).toHaveLength(1)
})
it('办理版本变化后不允许重放旧决定', async () => {
  const { writes } = await select('changed')
  fill('办理意见', reason)
  submit('驳回')
  await screen.findByText(/提交时版本 5/)
  expect(screen.queryByText('重试原请求')).toBeNull()
  expect(writes).toHaveLength(1)
})
it('草案响应丢失后重新核对申请，明确提示并仅沿用原键恢复草案', async () => {
  const { keys, queries } = await select('retry')
  edit()
  submit('保存修订草案')
  await screen.findByText(/无法直接确认草案是否已保存/)
  expect(queries.filter((url) => url.endsWith(id))).toHaveLength(2)
  fireEvent.click(await screen.findByText('重试原请求'))
  await screen.findByText('已存草案 · 版本 4')
  expect(keys[0]).toBeTruthy()
  expect(keys).toEqual([keys[0], keys[0]])
})

it('认领审核权限不授予管理员纠错队列的访问权', async () => {
  const { queries } = open('reviewer')
  await screen.findByText('当前账号无权访问此页面')
  expect(queries).toEqual([])
})
