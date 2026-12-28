import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createMockFetch } from '@/api/mock'
import type { components } from '@/api/generated/schema'
import { AppRoutes } from './AppRoutes'

type ReviewItem = components['schemas']['ReviewItem']

const id = (n: number) => '00000000-0000-4000-8000-' + String(n).padStart(12, '0')
function item(n: number): ReviewItem {
  return {
    achievement_id: id(n),
    title: '论文' + n,
    type: 'paper',
    record_version: n,
    visibility: 'private',
    review_status: 'pending',
    quality_flags: ['核对年份'],
    source_ids: [id(36)],
  }
}
const approved = (n: number): ReviewItem => ({
  ...item(n),
  review_status: 'reviewed',
  record_version: n + 1,
})
type Reply = { status?: number; body: object }
function page(items: ReviewItem[], total = items.length, page = 1) {
  return { body: { items, total, page, page_size: 20, has_next: page * 20 < total } }
}
function open(role: string, serve: (url: URL, init: RequestInit) => Reply) {
  const mock = createMockFetch('success')
  vi.stubEnv('VITE_API_MOCK', undefined)
  vi.stubGlobal('fetch', async (input: string, init: RequestInit) => {
    const url = new URL(input, 'https://example.invalid')
    if (url.pathname.startsWith('/api/v1/sessions/')) {
      const response = await mock(input, init)
      if (!input.endsWith('/current')) return response
      const session = await response.json()
      session.account.roles = [role]
      return Response.json(session, { headers: response.headers })
    }
    const request_id = new Headers(init.headers).get('X-Request-Id')!
    const { status = 200, body } = serve(url, init)
    return Response.json(
      { ...body, request_id, schema_version: '1.0' },
      {
        status,
        headers: {
          'X-Request-Id': request_id,
          'X-Schema-Version': '1.0',
          'Cache-Control': 'no-store',
        },
      },
    )
  })
  render(
    <MemoryRouter initialEntries={['/admin/review']}>
      <AppRoutes />
    </MemoryRouter>,
  )
}
const button = (name: string) => screen.getByRole('button', { name })
const click = (name: string) => fireEvent.click(button(name))
function submit(label: string) {
  fireEvent.change(screen.getByLabelText('审核理由'), { target: { value: ' 核对了正式来源 ' } })
  click(label)
  click('确认' + label)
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
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
})

it('普通用户不能读取审核队列', async () => {
  const serve = vi.fn(() => page([]))
  open('researcher', serve)
  await screen.findByText('当前账号无权访问此页面')
  expect(serve).not.toHaveBeenCalled()
})

it('按题名和审核结论翻页，修改条件后清空选择并回到第一页', async () => {
  const queries: URLSearchParams[] = []
  open('admin', (url) => {
    queries.push(url.searchParams)
    const current = Number(url.searchParams.get('page'))
    return page([item(current)], 21, current)
  })
  await screen.findByRole('table', { name: '成果审核队列' })
  expect(screen.getByRole('heading', { name: '成果审核' })).toBeTruthy()
  fireEvent.click(screen.getByLabelText('选择论文1'))
  click('下一页')
  await screen.findByText('论文2')
  expect(button('批量通过（0）').hasAttribute('disabled')).toBe(true)
  fireEvent.change(screen.getByRole('searchbox'), { target: { value: ' 论文1 ' } })
  fireEvent.change(screen.getByLabelText('审核结论'), { target: { value: 'pending' } })
  click('应用筛选')
  await screen.findByText('论文1')
  expect(Object.fromEntries(queries.at(-1)!)).toEqual({
    page: '1',
    page_size: '20',
    q: '论文1',
    review_status: 'pending',
  })
})

it.each([
  ['审核通过', item(1), 'reviewed', 'private'],
  ['驳回', item(1), 'rejected', 'private'],
  ['公开成果', approved(1), 'reviewed', 'public'],
  ['撤回公开', { ...approved(1), visibility: 'public' as const }, 'reviewed', 'private'],
] as const)(
  '审核人单项%s需理由和确认，提交所见版本，刷新当前状态',
  async (label, original, review_status, visibility) => {
    let work: ReviewItem = original
    const submissions: unknown[] = []
    open('reviewer', (url, init) => {
      if (init.method === 'GET') return page([work])
      submissions.push([url.pathname, JSON.parse(String(init.body))])
      work = { ...work, review_status, visibility, record_version: work.record_version + 1 }
      return { body: { work } }
    })
    await screen.findByText('论文1')
    expect(screen.queryByRole('checkbox')).toBeNull()
    click('核对论文1')
    expect(screen.getByText(id(36))).toBeTruthy()
    expect(screen.getByText('核对年份')).toBeTruthy()
    if (label === '驳回') fireEvent.click(screen.getByRole('radio', { name: /驳回/ }))
    expect(button(label).hasAttribute('disabled')).toBe(true)
    fireEvent.change(screen.getByLabelText('审核理由'), { target: { value: '确认依据' } })
    click(label)
    click('取消')
    expect(submissions).toHaveLength(0)
    submit(label)
    await screen.findByText(/已完成/)
    await screen.findByRole('table')
    expect(submissions).toEqual([
      [
        '/api/v1/achievements/' + original.achievement_id + '/decisions',
        {
          expected_version: original.record_version,
          review_status,
          visibility,
          reason: '核对了正式来源',
        },
      ],
    ])
    expect(screen.getByText(visibility === 'public' ? '已公开' : '私有')).toBeTruthy()
  },
)

it.each(['冲突', '回执缺项', '状态不符', '网络中断后重试'] as const)(
  '管理员批量审核时处理%s',
  async (scenario) => {
    const sent: { path: string; key: string | null; data: unknown }[] = []
    open('admin', (url, init) => {
      if (init.method === 'GET') return page([item(1), item(2), approved(3)])
      sent.push({
        path: url.pathname,
        key: new Headers(init.headers).get('Idempotency-Key'),
        data: JSON.parse(String(init.body)),
      })
      if (scenario === '冲突')
        return { status: 409, body: { code: 'CONFLICT', message: '版本冲突', current_version: 4 } }
      if (scenario === '回执缺项') return { body: { items: [approved(1)] } }
      if (scenario === '状态不符')
        return { body: { items: [approved(1), { ...approved(2), visibility: 'public' }] } }
      if (sent.length === 1) throw new TypeError('offline')
      return { body: { items: [approved(1), approved(2)] } }
    })
    await screen.findByText('论文1')
    expect(screen.getByLabelText('选择论文3').hasAttribute('disabled')).toBe(true)
    fireEvent.click(screen.getByLabelText('全选本页待审成果'))
    click('批量通过（2）')
    submit('批量通过')
    const warning = await screen.findByRole('alert')
    expect(screen.queryByText(/已通过 2 项成果/)).toBeNull()
    expect(sent[0]?.path).toBe('/api/v1/achievement-approvals')
    expect(sent[0]?.data).toEqual({
      works: [1, 2].map((n) => ({ achievement_id: id(n), expected_version: n })),
      reason: '核对了正式来源',
    })
    if (scenario === '网络中断后重试') {
      click('重试原请求')
      click('确认批量通过')
      await screen.findByText('已通过 2 项成果，全部保持私有。')
      expect(sent[0]?.key).toBeTruthy()
      expect(sent[1]).toEqual(sent[0])
    } else {
      expect(warning.textContent).toContain(scenario === '冲突' ? '整批未通过' : '核对结果')
      click('刷新审核队列')
      await screen.findByRole('table')
      expect(button('批量通过（0）').hasAttribute('disabled')).toBe(true)
      expect(sent).toHaveLength(1)
    }
  },
)

it('请求失败可重试，空队列和无权限不会显示为办理成功', async () => {
  let first = true
  open('admin', () => {
    if (first) {
      first = false
      return { status: 403, body: { code: 'FORBIDDEN', message: '无权操作' } }
    }
    return page([])
  })
  await screen.findByRole('alert')
  click('重试')
  await screen.findByText('没有符合条件的成果。')
  expect(screen.queryByText(/已完成/)).toBeNull()
})
