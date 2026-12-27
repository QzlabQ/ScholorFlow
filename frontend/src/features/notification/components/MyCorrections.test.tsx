import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { createApiClient } from '@/api/client'
import type { components } from '@/api/generated/schema'
import { MyCorrections } from './MyCorrections'

afterEach(cleanup)

type Item = components['schemas']['CorrectionPage']['items'][number]
const first: Item = {
  correction_id: crypto.randomUUID(),
  receipt_no: crypto.randomUUID(),
  state: 'submitted',
  target_id: crypto.randomUUID(),
  target_type: 'achievement',
  expected_version: 3,
  created_at: '2026-12-01T12:00:00Z',
  issue_type: 'metadata',
}
const second = {
  ...first,
  correction_id: crypto.randomUUID(),
  receipt_no: crypto.randomUUID(),
  issue_type: 'constructor',
}

function page(items: Item[], number = 1, total = items.length) {
  return { items, page: number, total, page_size: 10, has_next: total > 10 * number }
}

function detail(item: Item) {
  return {
    correction_id: item.correction_id,
    state: 'rejected',
    target_id: item.target_id,
    target_type: item.target_type,
    expected_version: item.expected_version,
    created_at: item.created_at,
    issue_type: item.issue_type,
    reason: '年份与原文不符',
    evidence_url: 'https://example.org/article',
    decision_reason: '已核实出版年份',
  }
}

function reply(init: RequestInit | undefined, data: object, status = 200) {
  const id = new Headers(init?.headers).get('X-Request-Id')!
  return Response.json(
    { request_id: id, schema_version: '1.0', ...data },
    {
      status,
      headers: { 'X-Request-Id': id, 'X-Schema-Version': '1.0', 'Cache-Control': 'no-store' },
    },
  )
}

function open(handle: typeof fetch) {
  const transport = vi.fn(handle)
  render(<MyCorrections api={createApiClient({ fetch: transport })} verify={async () => true} />)
  return transport
}

it('只查询本人，切换状态后回到第一页并清除上一页的记录', async () => {
  const transport = open(async (url, init) => {
    const params = new URL(String(url), 'https://example.org').searchParams
    if (params.has('state')) return reply(init, page([]))
    const n = Number(params.get('page'))
    return reply(init, page(n === 1 ? [first] : [second], n, 11))
  })
  fireEvent.click(await screen.findByRole('button', { name: '下一页' }))
  expect(await screen.findByText(second.receipt_no)).toBeTruthy()
  expect(screen.getByText('第 11 条，共 11 条申请')).toBeTruthy()
  expect(screen.getByText('其他问题')).toBeTruthy()
  fireEvent.change(screen.getByRole('combobox'), { target: { value: 'processing' } })
  expect(await screen.findByText('当前条件下没有申请。')).toBeTruthy()
  expect(screen.queryByText(second.receipt_no)).toBeNull()
  expect(transport.mock.calls.map(([url]) => url)).toEqual([
    '/api/v1/corrections?reporter_only=true&page=1&page_size=10',
    '/api/v1/corrections?reporter_only=true&page=2&page_size=10',
    '/api/v1/corrections?reporter_only=true&state=processing&page=1&page_size=10',
  ])
})

it('T-19 从当前列表展开详情，按新进度显示证据和处理理由，收起后不保留正文', async () => {
  const transport = open(async (url, init) =>
    reply(init, String(url).includes('?') ? page([first]) : detail(first)),
  )
  fireEvent.click(await screen.findByRole('button', { name: '查看详情' }))
  expect(await screen.findByText('已核实出版年份')).toBeTruthy()
  expect(screen.getByText('已驳回', { selector: 'dd' })).toBeTruthy()
  expect(transport.mock.calls[1]?.[0]).toBe('/api/v1/corrections/' + first.correction_id)
  expect(screen.getByText('年份与原文不符')).toBeTruthy()
  expect(screen.getByRole('link').getAttribute('rel')).toContain('noreferrer')
  fireEvent.click(screen.getByRole('button', { name: '收起详情' }))
  expect(screen.queryByText('年份与原文不符')).toBeNull()
})

it.each([
  { correction_id: second.correction_id },
  { target_id: crypto.randomUUID() },
  { target_type: 'portal' },
  { expected_version: 4 },
])('T-30 不显示与选中申请不匹配的详情 %o', async (change) => {
  open(async (url, init) =>
    reply(init, String(url).includes('?') ? page([first]) : { ...detail(first), ...change }),
  )
  fireEvent.click(await screen.findByRole('button', { name: '查看详情' }))
  expect((await screen.findByRole('alert')).textContent).toContain('请求编号')
  expect(screen.queryByText('年份与原文不符')).toBeNull()
})

it('改选时取消旧请求，迟到的正文与含凭据的证据链接都不可见', async () => {
  let resume!: () => void
  const gate = new Promise<void>((resolve) => {
    resume = resolve
  })
  const transport = open(async (url, init) => {
    if (String(url).includes('?')) return reply(init, page([first, second]))
    if (String(url).endsWith(first.correction_id)) {
      await gate
      return reply(init, detail(first))
    }
    return reply(init, {
      ...detail(second),
      reason: '第二项说明',
      evidence_url: 'https://user:secret@example.org/',
    })
  })
  const [a, b] = await screen.findAllByRole('button', { name: '查看详情' })
  fireEvent.click(a!)
  await waitFor(() => expect(transport).toHaveBeenCalledTimes(2))
  fireEvent.click(b!)
  expect(await screen.findByText('第二项说明')).toBeTruthy()
  expect(transport.mock.calls[1]?.[1]?.signal?.aborted).toBe(true)
  await act(async () => resume())
  expect(screen.queryByText('年份与原文不符')).toBeNull()
  expect(screen.queryByRole('link')).toBeNull()
  expect(screen.queryByText(/secret/)).toBeNull()
})

it('列表中断可重试，未获授权的详情不显示服务器原文', async () => {
  let failed = false
  open(async (url, init) => {
    if (!failed) {
      failed = true
      throw new TypeError('连接中断')
    }
    if (String(url).includes('?')) return reply(init, page([first]))
    return reply(init, { code: 'FORBIDDEN', message: '内部错误原文' }, 403)
  })
  fireEvent.click(await screen.findByRole('button', { name: '重试' }))
  fireEvent.click(await screen.findByRole('button', { name: '查看详情' }))
  expect((await screen.findByRole('alert')).textContent).toContain('未获授权')
  expect(screen.queryByText(/内部错误原文/)).toBeNull()
})
