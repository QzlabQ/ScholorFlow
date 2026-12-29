import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter, useLocation } from 'react-router'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createMockFetch } from '@/api/mock'
import { AppRoutes } from './AppRoutes'

beforeEach(() => {
  const mock = createMockFetch('success')
  vi.stubEnv('VITE_API_MOCK', undefined)
  vi.stubGlobal('fetch', async (...args: Parameters<typeof fetch>) => {
    const response = await mock(...args)
    if (String(args[0]).startsWith('/api/v1/admin/accounts?')) {
      const { headers } = response
      return Response.json(
        {
          request_id: headers.get('X-Request-Id'),
          schema_version: '1.0',
          items: [],
          page: 1,
          page_size: 20,
          total: 0,
        },
        { headers },
      )
    }
    if (args[0] !== '/api/v1/sessions/current') return response
    const body = await response.json()
    body.account.roles = ['admin', 'researcher']
    return Response.json(body, { headers: response.headers })
  })
})

afterEach(() => {
  cleanup()
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
})

function CurrentLocation() {
  const location = useLocation()
  return <output data-testid="current-location">{location.pathname + location.search}</output>
}

function openPage(path = '/') {
  render(
    <MemoryRouter initialEntries={[path]}>
      <>
        <AppRoutes />
        <CurrentLocation />
      </>
    </MemoryRouter>,
  )
}

it('公开页与管理工作区提供明确的导航区域和当前页标记', async () => {
  openPage()
  expect(screen.getByRole('navigation', { name: '公开页面' })).toBeTruthy()
  expect(screen.getByRole('link', { name: '成果检索' }).getAttribute('aria-current')).toBe('page')
  fireEvent.click(await screen.findByRole('link', { name: '工作区' }))
  expect(screen.getByRole('complementary', { name: '管理工作区' })).toBeTruthy()
  expect(screen.getByRole('navigation', { name: '管理工作区导航' })).toBeTruthy()
  expect(screen.getByRole('link', { name: '返回前台' })).toBeTruthy()
})

it('支持关键词检索、对象切换、分面筛选和条件变化回第一页', async () => {
  openPage()
  await waitFor(() => expect(screen.getAllByRole('article')).toHaveLength(3))
  fireEvent.change(screen.getByRole('searchbox'), { target: { value: '知识图谱' } })
  fireEvent.click(screen.getByRole('button', { name: '检索' }))
  await waitFor(() => expect(screen.getAllByRole('article')).toHaveLength(1))
  expect(screen.getAllByText('论文')[0]?.parentElement?.textContent).toContain('1')
  expect(screen.queryByText('项目')).toBeNull()
  fireEvent.click(screen.getByRole('tab', { name: '学者' }))
  await waitFor(() => expect(screen.getByText(/没有匹配项/)).toBeTruthy())
  expect(screen.getByTestId('current-location').textContent).toContain('page=1')
  await waitFor(() =>
    expect(screen.getByTestId('current-location').textContent).toContain(
      'snapshot_token=00000000-0000-4000-8000-000000000099',
    ),
  )
})

it('提示并可重试服务故障，保留检索条件', async () => {
  const unavailable = createMockFetch('unavailable')
  const guest = createMockFetch('expired')
  vi.stubGlobal('fetch', (url: string, init?: RequestInit) =>
    url === '/api/v1/sessions/current' ? guest(url, init) : unavailable(url, init),
  )
  openPage('/?q=图谱')
  await waitFor(() => expect(screen.getByRole('alert').textContent).toContain('请求编号'))
  fireEvent.click(screen.getByRole('button', { name: '重试' }))
  await waitFor(() => expect(screen.getByRole('alert').textContent).toContain('请求编号'))
  expect(screen.getByDisplayValue('图谱')).toBeTruthy()
})

it('领域分组只统计当前结果中的领域，类型筛选和空结果都正确', async () => {
  openPage('/?type=project')
  await waitFor(() => expect(screen.getAllByRole('article')).toHaveLength(1))
  expect(screen.getByText('数字人文')).toBeTruthy()
  expect(screen.queryByText('计算机与信息科学')).toBeNull()

  cleanup()
  openPage('/?q=没有匹配项')
  await waitFor(() => expect(screen.getByText(/没有匹配项/)).toBeTruthy())
  expect(screen.queryByText('数字人文')).toBeNull()
  expect(screen.queryByText('计算机与信息科学')).toBeNull()
})

it('年份范围无效时不发送检索，并允许更正后查询', async () => {
  openPage('/?year_from=2026&year_to=2020')
  expect(screen.getByRole('alert').textContent).toContain('起始年不晚于结束年')
  fireEvent.change(screen.getByLabelText('结束年'), { target: { value: '2026' } })
  fireEvent.click(screen.getByRole('button', { name: '应用年份' }))
  await waitFor(() => expect(screen.queryByRole('alert')).toBeNull())
  await waitFor(() => expect(screen.getAllByRole('article')).toHaveLength(1))
})

it('异步提示可以替换关键词并提交新查询', async () => {
  openPage()
  await waitFor(() => expect(screen.getAllByRole('article')).toHaveLength(3))
  fireEvent.change(screen.getByRole('searchbox'), { target: { value: '知识' } })
  await waitFor(() => expect(screen.getByRole('option', { name: /知识图谱/ })).toBeTruthy())
  fireEvent.click(screen.getByRole('option', { name: /知识图谱/ }))
  expect((screen.getByRole('searchbox') as HTMLInputElement).value).toContain('知识图谱')
  fireEvent.click(screen.getByRole('button', { name: '检索' }))
  await waitFor(() => expect(screen.getAllByRole('article')).toHaveLength(1))
})

it('机构和作者关联筛选只返回匹配的公开成果', async () => {
  openPage('/?author_id=00000000-0000-4000-8000-000000000011')
  await waitFor(() => expect(screen.getAllByRole('article')).toHaveLength(2))
  expect(screen.getByText(/面向学术文献/)).toBeTruthy()
  expect(screen.getByText(/开放学术数据/)).toBeTruthy()
})

it('从地址恢复条件，旧凭据失效时提示重新检索并保留条件', async () => {
  openPage('/?q=图谱&page=2&page_size=1&snapshot_token=00000000-0000-4000-8000-000000000001')
  await waitFor(() => expect(screen.getByRole('alert').textContent).toContain('过期'))
  expect(screen.getByDisplayValue('图谱')).toBeTruthy()
  fireEvent.click(screen.getByRole('button', { name: '重新检索' }))
  await waitFor(() => expect(screen.queryByRole('alert')).toBeNull())
  expect(screen.getByDisplayValue('图谱')).toBeTruthy()
})

it('从未知地址可以返回检索页', () => {
  openPage('/missing')
  fireEvent.click(screen.getByRole('link', { name: '返回成果检索' }))
  expect(screen.getByRole('search')).toBeTruthy()
})

it.each([
  ['/researcher', '个人门户'],
  ['/researcher/works', '成果展示'],
  ['/researcher/account', '个人资料与账号安全'],
  ['/admin', '管理工作台'],
])('工作区地址 %s 加载共享页面与可交互组件', async (path, title) => {
  openPage(path)
  if (path === '/researcher' || path === '/researcher/works') {
    expect(await screen.findByRole('heading', { name: title })).toBeTruthy()
    expect(screen.getByRole('link', { name: '查看认领进度' })).toBeTruthy()
    return
  }
  expect(await screen.findByRole('heading', { name: title })).toBeTruthy()
  if (path === '/researcher/account') {
    expect(screen.getByRole('heading', { name: '个人资料' })).toBeTruthy()
    expect(screen.getByRole('heading', { name: '修改密码' })).toBeTruthy()
    return
  }
  expect(screen.getByRole('table')).toBeTruthy()
  expect(screen.getByRole('button', { name: '应用筛选' })).toBeTruthy()
})

it.each([
  ['/admin/', '管理工作台'],
  ['/Admin', '管理工作台'],
  ['/admin/tasks/', '采集任务'],
  ['/admin/accounts', '账号管理'],
  ['/RESEARCHER/Works/?tab=1', '成果展示'],
])('路由 %s 的标题与当前导航一致', async (path, title) => {
  openPage(path)
  expect(await screen.findByRole('heading', { name: title })).toBeTruthy()
  expect(screen.getByRole('link', { name: title, current: 'page' })).toBeTruthy()
})

it('从首页进入工作区，切换功能时清空筛选和页码', async () => {
  openPage('/?type=paper')
  fireEvent.click(await screen.findByRole('link', { name: '工作区' }))
  fireEvent.change(screen.getByRole('textbox'), { target: { value: 'SF-2026' } })
  fireEvent.click(screen.getByRole('button', { name: '应用筛选' }))
  fireEvent.click(screen.getByRole('button', { name: '下一页' }))
  expect(screen.getByText('SF-2026-004')).toBeTruthy()
  fireEvent.click(screen.getByRole('link', { name: '账号管理' }))
  await screen.findByText('没有符合条件的账号，请调整筛选条件。')
  const search = screen.getByRole('searchbox', { name: '登录名或显示名' })
  expect(search).toHaveProperty('value', '')
  fireEvent.click(screen.getByRole('link', { name: '管理工作台' }))
  expect(screen.getByDisplayValue('')).toBeTruthy()
  expect(screen.getByText('SF-2026-001')).toBeTruthy()
  expect(screen.getByText(/第 1 页/)).toBeTruthy()
})

it('个人工作区未获授权时提供认领入口', async () => {
  openPage()
  fireEvent.click(await screen.findByRole('button', { name: 'researcher01' }))
  fireEvent.click(screen.getByRole('link', { name: '个人工作区' }))
  expect(await screen.findByRole('heading', { name: '个人门户' })).toBeTruthy()
  expect(screen.getByRole('link', { name: '查看认领进度' }).getAttribute('href')).toBe(
    '/researcher/claims',
  )
})

it('工作台支持空结果、加载和重试，重试后保留本页筛选', async () => {
  openPage('/admin')
  await screen.findByRole('heading', { name: '管理工作台' })
  fireEvent.change(screen.getByRole('textbox'), { target: { value: '不存在' } })
  fireEvent.click(screen.getByRole('button', { name: '应用筛选' }))
  expect(screen.getByText('当前条件下没有记录。')).toBeTruthy()
  fireEvent.click(screen.getByRole('button', { name: '预览加载' }))
  expect(screen.getByText('正在读取示例记录')).toBeTruthy()
  fireEvent.click(screen.getByRole('button', { name: '预览错误' }))
  expect(screen.getByRole('alert')).toBeTruthy()
  fireEvent.click(screen.getByRole('button', { name: '重试' }))
  expect(screen.getByDisplayValue('不存在')).toBeTruthy()
  expect(screen.getByText('当前条件下没有记录。')).toBeTruthy()
})
