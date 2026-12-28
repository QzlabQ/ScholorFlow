import { cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, it, vi } from 'vitest'
import { createMockFetch } from '@/api/mock'
import { AppRoutes } from '@/routes/AppRoutes'

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

function open(transport = createMockFetch('success')) {
  vi.stubGlobal('fetch', transport)
  render(
    <MemoryRouter initialEntries={['/statistics']}>
      <AppRoutes />
    </MemoryRouter>,
  )
}

function change(label: string, value: string) {
  fireEvent.change(screen.getByLabelText(label), { target: { value } })
}

it('T-12 区分真实零值、年度覆盖未知和样本不足，学者按编号去重', { timeout: 15000 }, async () => {
  open()
  const table = await screen.findByRole(
    'table',
    { name: '年度明细', hidden: true },
    { timeout: 8000 },
  )
  const rows = within(table).getAllByRole('row', { hidden: true })
  expect(rows[1]?.textContent).toBe('2022 年0样本不足')
  expect(rows[2]?.textContent).toBe('2023 年—覆盖未知')
  expect(screen.getByText('已确认学者').parentElement?.textContent).toContain('2人')
  fireEvent.click(screen.getByRole('button', { name: '学者人数' }))
  expect(table.textContent).toContain('2026 年2')
  expect(screen.getByText(/公开版本/).textContent).toContain('公开版本 7')
})

it('T-27 保留并列名次，年份、机构、领域和类型共同更新统计范围', async () => {
  const calls = vi.fn(createMockFetch('success'))
  open(calls)
  const table = await screen.findByRole('table', { name: '机构明细', hidden: true })
  expect(
    within(table)
      .getAllByRole('row', { hidden: true })
      .slice(1)
      .map((r) => r.querySelector('td')?.textContent),
  ).toEqual(['1', '1'])
  change('起始年份', '2025')
  change('结束年份', '2024')
  fireEvent.click(screen.getByText('更新统计'))
  expect(screen.getByRole('alert').textContent).toContain('不能晚于')
  change('结束年份', '2026')
  change('机构', '00000000-0000-4000-8000-000000000021')
  change('主领域', '00000000-0000-4000-8000-000000000041')
  fireEvent.click(screen.getByLabelText('论文'))
  fireEvent.click(screen.getByText('更新统计'))
  expect((await screen.findByText('公开成果')).parentElement?.textContent).toContain('1项')
  const urls = calls.mock.calls
    .map(([url]) => new URL(String(url), 'https://example.org'))
    .filter((url) => url.searchParams.has('year_from'))
  expect(urls.some((url) => url.pathname.endsWith('/institutions'))).toBe(true)
  expect(urls.some((url) => url.searchParams.get('metric') === 'scholar_count')).toBe(true)
  for (const { searchParams: q } of urls) {
    expect(q.get('year_to')).toBe('2026')
    if (q.has('min_weight')) expect(q.has('type')).toBe(false)
    else expect(q.get('type')).toBe('paper')
    expect(q.get('institution_id')).toMatch(/021$/)
    expect(q.get('domain_id')).toMatch(/041$/)
  }
  fireEvent.click(screen.getByLabelText('论文'))
  fireEvent.click(screen.getByLabelText('奖励'))
  fireEvent.click(screen.getByText('更新统计'))
  expect(await screen.findByText(/没有符合条件/)).toBeTruthy()
  expect(screen.queryByText('机构排名')).toBeNull()
  fireEvent.click(screen.getByText('重置'))
  expect(await screen.findByText('机构排名')).toBeTruthy()
})

it('组合筛选后重置，表单、统计请求和图表一起恢复到初始范围', async () => {
  const calls = vi.fn(createMockFetch('success'))
  open(calls)
  const fields = () =>
    Object.fromEntries(
      new FormData(screen.getByRole<HTMLFormElement>('form', { name: '统计筛选' })),
    )
  const annualTable = async () =>
    (await screen.findByRole('table', { name: '年度明细', hidden: true }, { timeout: 8000 }))
      .textContent
  const initial = await annualTable()
  const institution = '00000000-0000-4000-8000-000000000021'
  const domain = '00000000-0000-4000-8000-000000000041'
  change('起始年份', '2025')
  change('结束年份', '2026')
  change('机构', institution)
  change('主领域', domain)
  fireEvent.click(screen.getByLabelText('论文'))
  fireEvent.click(screen.getByText('更新统计'))
  expect(await annualTable()).not.toBe(initial)
  expect(fields()).toEqual({ from: '2025', to: '2026', institution, domain, paper: 'on' })
  await screen.findByRole('table', { name: '合作关系明细' })

  calls.mockClear()
  fireEvent.click(screen.getByText('重置'))
  expect(await annualTable()).toBe(initial)
  expect(fields()).toEqual({ from: '', to: '', institution: '', domain: '' })
  expect(calls).toHaveBeenCalled()
  for (const [url] of calls.mock.calls) {
    const params = new URL(String(url), 'https://example.org').searchParams
    for (const key of ['year_from', 'year_to', 'institution_id', 'domain_id', 'type']) {
      expect(params.has(key)).toBe(false)
    }
  }
})

it('同名机构可按编号区分，未知年份单列', async () => {
  const fetchMock = createMockFetch('success')
  open(async (input, init) => {
    const response = await fetchMock(input, init)
    const data = await response.json()
    if (data.query?.dimensions[0] === 'institution') {
      for (const group of data.groups) group.values[0].label = '同名大学'
    }
    if (data.items) for (const item of data.items) item.name = '同名大学'
    if (data.query?.dimensions[0] === 'year')
      data.groups.push({
        values: [{ dimension: 'year', key: 'unknown', label: '年份未知' }],
        count: 1,
        coverage: 'known',
        low_sample: true,
      })
    return Response.json(data, { headers: response.headers })
  })
  await screen.findByText(/年份未知的成果数/)
  const labels = screen.getAllByRole('option', { name: /同名大学/ }).map((e) => e.textContent)
  expect(new Set(labels).size).toBe(2)
  for (const label of labels)
    expect(screen.getByText('查看机构明细').parentElement?.textContent).toContain(label)
})

it('统计服务出错时展示请求编号，重试成功后恢复', async () => {
  open(createMockFetch('unavailable'))
  const dashboard = within(await screen.findByRole('main'))
  expect((await dashboard.findByRole('alert')).textContent).toMatch(/请求编号 .{36}/)
  expect(dashboard.queryByText(/没有符合条件/)).toBeNull()
  vi.stubGlobal('fetch', createMockFetch('success'))
  fireEvent.click(dashboard.getByRole('button', { name: '重试' }))
  expect(await dashboard.findByText('公开成果')).toBeTruthy()
})

it('公开版本发生变化时不会把旧的机构排名与新统计混在一起', async () => {
  const base = createMockFetch('success')
  open(async (input, init) => {
    const response = await base(input, init)
    if (!String(input).includes('/statistics/institutions')) return response
    return Response.json(
      { ...(await response.json()), data_version: 6 },
      { headers: response.headers },
    )
  })
  expect((await screen.findByRole('alert')).textContent).toContain('统计数据已变化')
  expect(screen.queryByText('公开成果')).toBeNull()
})

it('T-27 合著论文形成一条关系，按学者、年份和最低次数筛选后显示空结果', async () => {
  const calls = vi.fn(createMockFetch('success'))
  open(calls)
  const table = await screen.findByRole('table', { name: '合作关系明细' })
  expect(within(table).getAllByRole('row')).toHaveLength(2)
  expect(table.textContent).toContain('林晓宁')
  expect(table.textContent).toContain('陈之远')
  expect(table.textContent).toContain('1 篇')
  change('学者节点', '00000000-0000-4000-8000-000000000011')
  expect(await screen.findByRole('table', { name: '合作关系明细' })).toBeTruthy()
  const networkCalls = calls.mock.calls
    .map(([url]) => new URL(String(url), 'https://example.org'))
    .filter((url) => url.pathname.endsWith('/collaborations'))
  expect(networkCalls.at(-1)?.searchParams.get('author_id')).toMatch(/011$/)
  expect(networkCalls.at(-1)?.searchParams.has('type')).toBe(false)
  change('最低合作次数', '2')
  expect(await screen.findByText(/当前范围没有符合条件的合作关系/)).toBeTruthy()
  expect(screen.queryByRole('table', { name: '合作关系明细' })).toBeNull()
  change('起始年份', '2025')
  change('结束年份', '2025')
  fireEvent.click(screen.getByText('更新统计'))
  expect(await screen.findByText(/当前范围没有符合条件的合作关系/)).toBeTruthy()
})

it('清空后重新输入原筛选值仍显示合作关系明细', async () => {
  open()
  expect(await screen.findByRole('table', { name: '合作关系明细' })).toBeTruthy()
  change('最低合作次数', '')
  change('最低合作次数', '1')
  change('节点上限', '')
  change('节点上限', '100')
  expect(await screen.findByRole('table', { name: '合作关系明细' })).toBeTruthy()
  expect(screen.queryByText('正在获取合作关系…')).toBeNull()
})

it('合作关系请求失败时显示请求编号，重试后恢复', async () => {
  const base = createMockFetch('success')
  let unavailable = true
  open(async (input, init) => {
    if (String(input).includes('/statistics/collaborations') && unavailable) {
      unavailable = false
      return Response.json(
        {
          code: 'SERVICE_UNAVAILABLE',
          message: '暂不可用',
          request_id: crypto.randomUUID(),
          schema_version: '1.0',
        },
        {
          status: 503,
          headers: { 'X-Schema-Version': '1.0', 'X-Request-Id': crypto.randomUUID() },
        },
      )
    }
    return base(input, init)
  })
  expect((await screen.findByRole('alert')).textContent).toContain('请求编号')
  fireEvent.click(screen.getByRole('button', { name: '重试合作关系' }))
  expect(await screen.findByRole('table', { name: '合作关系明细' })).toBeTruthy()
})

it('合作关系公开版本与基础统计不一致时要求刷新整页', async () => {
  const base = createMockFetch('success')
  let stale = true
  open(async (input, init) => {
    const response = await base(input, init)
    if (!String(input).includes('/statistics/collaborations') || !stale) return response
    stale = false
    return Response.json(
      { ...(await response.json()), data_version: 6 },
      { headers: response.headers },
    )
  })
  expect((await screen.findByRole('alert')).textContent).toContain('公开资料版本已变化')
  expect(screen.queryByRole('table', { name: '合作关系明细' })).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: '刷新统计' }))
  expect(await screen.findByRole('table', { name: '合作关系明细' })).toBeTruthy()
})

it('学者节点筛选只展示与本人直接相连的边', async () => {
  const base = createMockFetch('success')
  const third = '00000000-0000-4000-8000-000000000013'
  open(async (input, init) => {
    const response = await base(input, init)
    if (!String(input).includes('/statistics/collaborations')) return response
    const data = await response.json()
    data.nodes.push({ id: third, name: '周明' })
    data.edges.push(
      { first_id: data.nodes[0].id, second_id: third, weight: 1 },
      { first_id: data.nodes[1].id, second_id: third, weight: 1 },
    )
    return Response.json(data, { headers: response.headers })
  })
  const table = await screen.findByRole('table', { name: '合作关系明细' })
  expect(within(table).getAllByRole('row')).toHaveLength(4)
  change('学者节点', '00000000-0000-4000-8000-000000000011')
  await screen.findByText('仅展示与所选学者直接相连的关系。')
  expect(
    within(screen.getByRole('table', { name: '合作关系明细' })).getAllByRole('row'),
  ).toHaveLength(3)
})
