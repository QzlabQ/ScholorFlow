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
const event = crypto.randomUUID()
const target = crypto.randomUUID()
const date = new Date().toISOString()
const click = (name: string) => fireEvent.click(screen.getByRole('button', { name }))
const fill = (name: string, value: string) =>
  fireEvent.change(screen.getByLabelText(name), { target: { value } })
function open(mode = 'admin') {
  const mock = createMockFetch('success')
  const requests: string[] = []
  const writes: unknown[] = []
  const keys: (string | null)[] = []
  let read = false
  let queued = false
  vi.stubEnv('VITE_API_MOCK', undefined)
  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    if (url.startsWith('/api/v1/sessions/')) {
      const response = await mock(url, init)
      if (url.endsWith('/current') && mode !== 'personal' && mode !== 'denied') {
        const body = await response.json()
        body.account.roles = ['admin']
        return Response.json(body, { headers: response.headers })
      }
      return response
    }
    requests.push(url)
    const headers = new Headers(init?.headers)
    const request_id = headers.get('X-Request-Id')!
    const reply = (body: object, status = 200) =>
      Response.json(
        { ...body, request_id, schema_version: '1.0' },
        {
          status,
          headers: {
            'X-Request-Id': request_id,
            'X-Schema-Version': '1.0',
            'Cache-Control': 'no-store',
            ...(status === 202 && {
              'Retry-After': '1',
              Location: '/api/v1/notifications/' + event + '/attempts',
            }),
          },
        },
      )
    const page = (items: object[]) =>
      reply({ items, total: items.length, has_next: false, page: 1, page_size: 20 })
    const notice = {
      event_id: event,
      target_id: target,
      status: 'accepted',
      created_at: date,
      read_at: null,
    }
    if (init?.body) {
      writes.push(JSON.parse(String(init.body)))
      keys.push(headers.get('Idempotency-Key'))
      if (url.endsWith('/read-status')) {
        read = true
        return reply({ notice: { ...notice, read_at: date } })
      }
      if (mode === 'retry' && writes.length === 1) throw new TypeError()
      queued = true
      if (mode === 'conflict') return reply({ code: 'CONFLICT', message: '记录变化' }, 409)
      return reply({ event_id: event, attempt_no: 5, channel: 'email', state: 'pending' }, 202)
    }
    if (url.includes('/attempts')) {
      const rows = Array.from({ length: queued || mode === 'sent' ? 5 : 4 }, (_, i) => ({
        event_id: event,
        channel: 'email',
        attempt_no: i + 1,
        scheduled_at: date,
        state: i < 4 ? 'failed' : queued ? 'pending' : 'sent',
      }))
      return page([...rows, { ...rows[0], channel: 'other' }])
    }
    if (url.includes('/audit-logs'))
      return page([
        {
          log_id: crypto.randomUUID(),
          object_type: 'correction',
          object_id: target,
          related_request_id: event,
          action: 'accepted',
          system_actor: 'worker',
          created_at: date,
        },
      ])
    return page(read ? [] : [notice])
  })
  render(
    <MemoryRouter
      initialEntries={[mode === 'personal' ? '/researcher/messages' : '/admin/notifications']}
    >
      <AppRoutes />
    </MemoryRouter>,
  )
  return { requests, writes, keys }
}

async function deliveries(mode: string) {
  const result = open(mode)
  await screen.findByLabelText('消息编号')
  fill('消息编号', event)
  click('查询投递')
  await screen.findByText(/email · 第 4 次/)
  return result
}
function resend() {
  click('人工重发')
  fill('重发原因', '人工核实后重试')
  click('申请重发')
  click('确认重发')
}
it('未读筛选不会写入，点击后只标记当前消息', async () => {
  const { requests, writes } = open('personal')
  await screen.findByText('标为已读')
  fireEvent.click(screen.getByLabelText('只看未读'))
  await screen.findByText('标为已读')
  expect(writes).toEqual([])
  expect(requests.at(-1)).toContain('unread_only=true')
  click('标为已读')
  await screen.findByText('没有未读消息')
  expect(writes).toEqual([{ read: true }])
  expect(requests).toContain('/api/v1/notifications/' + event + '/read-status')
})
it('普通用户无权读取后台记录', async () => {
  const { requests } = open('denied')
  await screen.findByText('当前账号无权访问此页面')
  expect(requests).toEqual([])
})
it('成功渠道及自动尝试未耗尽的渠道不能重发', async () => {
  await deliveries('sent')
  expect(screen.queryByText('人工重发')).toBeNull()
})
it('按渠道最新失败序号重发，响应丢失后复用请求键', async () => {
  const { writes, keys } = await deliveries('retry')
  resend()
  fireEvent.click(await screen.findByText('重试原请求'))
  await screen.findByText(/第 5 次投递已受理/)
  await screen.findByText(/email · 第 5 次 · 待投递/, {}, { timeout: 3000 })
  expect(keys[0]).toBeTruthy()
  expect(keys).toEqual([keys[0], keys[0]])
  expect(writes[0]).toEqual({ channel: 'email', expected_attempt_no: 4, reason: '人工核实后重试' })
  expect(writes[1]).toEqual(writes[0])
  expect(screen.queryByText('人工重发')).toBeNull()
})
it('其他管理员已申请时刷新记录，不重复发起', async () => {
  const { writes } = await deliveries('conflict')
  resend()
  await screen.findByText(/序号已变化/)
  await screen.findByText(/email · 第 5 次 · 待投递/, {}, { timeout: 3000 })
  expect(writes).toHaveLength(1)
  expect(screen.queryByText('人工重发')).toBeNull()
})
it('按对象和原请求编号联合查询操作记录', async () => {
  const { requests } = open()
  fireEvent.click(await screen.findByRole('button', { name: '操作记录' }))
  await screen.findByText(/correction · accepted/)
  fill('对象编号', target)
  fill('原请求编号', event)
  click('查询记录')
  await screen.findByText(/correction · accepted/)
  expect(requests.at(-1)).toContain('object_id=' + target)
  expect(requests.at(-1)).toContain('request_id=' + event)
})
