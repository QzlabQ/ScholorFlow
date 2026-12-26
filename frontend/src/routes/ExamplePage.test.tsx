import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createMockFetch } from '@/api/mock'
import { AppRoutes } from './AppRoutes'

beforeEach(() => {
  const mock = createMockFetch('success')
  vi.stubEnv('VITE_API_MOCK', undefined)
  vi.stubGlobal('fetch', async (...args: Parameters<typeof fetch>) => {
    const response = await mock(...args)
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

function openPage(path = '/') {
  render(
    <MemoryRouter initialEntries={[path]}>
      <AppRoutes />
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

it('按作者检索后可以继续筛选成果类型', () => {
  openPage()
  expect(screen.getAllByRole('article')).toHaveLength(4)
  fireEvent.change(screen.getByRole('searchbox'), { target: { value: ' 陈之远 ' } })
  fireEvent.click(screen.getByRole('button', { name: '检索' }))
  expect(screen.getAllByRole('article')).toHaveLength(2)
  fireEvent.click(screen.getByRole('button', { name: /专利/ }))
  expect(screen.getAllByRole('article')).toHaveLength(1)
  expect(screen.getByRole('article').textContent).toContain('文献关联')
  fireEvent.click(screen.getByRole('button', { name: /全部类型/ }))
  expect(screen.getAllByRole('article')).toHaveLength(2)
})

it('从地址恢复题名和类型，结果为空时可以清除条件', () => {
  openPage('/?q=图谱&kind=专著')
  expect(screen.getByDisplayValue('图谱')).toBeTruthy()
  expect(screen.getByText(/没有符合条件的成果/)).toBeTruthy()
  fireEvent.click(screen.getByRole('link', { name: '清除条件' }))
  expect(screen.getAllByRole('article')).toHaveLength(4)
  expect(screen.getByDisplayValue('')).toBeTruthy()
})

it('从未知地址可以返回检索页', () => {
  openPage('/missing')
  fireEvent.click(screen.getByRole('link', { name: '返回成果检索' }))
  expect(screen.getByRole('search')).toBeTruthy()
})

it.each([
  ['/researcher', '个人门户'],
  ['/researcher/works', '成果展示'],
  ['/researcher/claims', '认领进度'],
  ['/researcher/account', '账号安全'],
  ['/admin', '管理工作台'],
  ['/admin/tasks', '采集任务'],
  ['/admin/review', '成果审核'],
  ['/admin/accounts', '账号管理'],
])('工作区地址 %s 加载共享页面与可交互组件', async (path, title) => {
  openPage(path)
  expect(await screen.findByRole('heading', { name: title })).toBeTruthy()
  expect(screen.getByRole('table')).toBeTruthy()
  expect(screen.getByRole('button', { name: '应用筛选' })).toBeTruthy()
})

it.each([
  ['/admin/', '管理工作台'],
  ['/Admin', '管理工作台'],
  ['/admin/tasks/', '采集任务'],
  ['/RESEARCHER/Works/?tab=1', '成果展示'],
])('路由 %s 的标题与当前导航一致', async (path, title) => {
  openPage(path)
  expect(await screen.findByRole('heading', { name: title })).toBeTruthy()
  expect(screen.getByRole('link', { name: title, current: 'page' })).toBeTruthy()
})

it('从首页进入工作区，切换功能时清空筛选和页码', async () => {
  openPage('/?kind=论文')
  fireEvent.click(await screen.findByRole('link', { name: '工作区' }))
  fireEvent.click(screen.getByRole('link', { name: '采集任务' }))
  fireEvent.change(screen.getByRole('textbox'), { target: { value: 'SF-2026' } })
  fireEvent.click(screen.getByRole('button', { name: '应用筛选' }))
  fireEvent.click(screen.getByRole('button', { name: '下一页' }))
  expect(screen.getByText('SF-2026-004')).toBeTruthy()
  fireEvent.click(screen.getByRole('link', { name: '账号管理' }))
  expect(screen.getByDisplayValue('')).toBeTruthy()
  expect(screen.getByText('SF-2026-001')).toBeTruthy()
  expect(screen.getByText(/第 1 页/)).toBeTruthy()
})

it('个人工作区支持空结果、加载和重试，重试后保留本页筛选', async () => {
  openPage()
  fireEvent.click(await screen.findByRole('button', { name: 'researcher01' }))
  fireEvent.click(screen.getByRole('link', { name: '个人工作区' }))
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
