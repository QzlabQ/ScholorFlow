import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, it, vi } from 'vitest'
import { createMockFetch } from '@/api/mock'
import { AppRoutes } from './AppRoutes'

afterEach(() => {
  cleanup()
  vi.useRealTimers()
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
})

function open(pathname: string, transport: typeof fetch, state?: unknown) {
  vi.stubEnv('VITE_API_MOCK', undefined)
  vi.stubGlobal('fetch', transport)
  render(
    <MemoryRouter initialEntries={[{ pathname, state }]}>
      <AppRoutes />
    </MemoryRouter>,
  )
}

it('会话暂不可用时隐藏私人页面，允许重试并恢复原工作区', async () => {
  const transport = vi
    .fn(createMockFetch('success'))
    .mockImplementationOnce(createMockFetch('unavailable'))
  open('/researcher/works', transport)
  expect(screen.queryByRole('heading', { name: '成果展示' })).toBeNull()
  const error = await screen.findByRole('alert')
  expect(error.textContent).toContain('服务暂不可用')
  expect(error.textContent).toContain('请求编号')
  expect(screen.queryByRole('heading', { name: '成果展示' })).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: '重试' }))
  expect(await screen.findByRole('heading', { name: '成果展示' })).toBeTruthy()
  expect(transport).toHaveBeenCalledTimes(2)
})

it('T-32、T-34 回到仍可见的窗口时复核身份，过期后回到登录页', async () => {
  const transport = vi
    .fn(createMockFetch('expired'))
    .mockImplementationOnce(createMockFetch('success'))
  open('/researcher/works', transport)
  expect(await screen.findByRole('heading', { name: '成果展示' })).toBeTruthy()
  fireEvent.focus(window)
  expect(await screen.findByText(/登录已过期/)).toBeTruthy()
  expect(screen.queryByRole('heading', { name: '成果展示' })).toBeNull()
})

it('回焦核实身份期间隐藏旧工作区和账号操作，同一会话恢复后保留输入', async () => {
  const mock = createMockFetch('success')
  let resume!: () => void
  const transport = vi
    .fn<typeof fetch>(async (url, init) => {
      await new Promise<void>((resolve) => {
        resume = resolve
      })
      return mock(url, init)
    })
    .mockImplementationOnce(mock)
  open('/researcher/works', transport)
  const input = await screen.findByRole('textbox', { name: '学者姓名' })
  fireEvent.change(input, { target: { value: '我的记录' } })
  fireEvent.focus(window)
  expect(await screen.findByText('正在核实登录状态')).toBeTruthy()
  expect(screen.queryByRole('button', { name: 'researcher01' })).toBeNull()
  expect(screen.queryByRole('heading', { name: '成果展示' })).toBeNull()
  resume()
  expect(await screen.findByRole('button', { name: 'researcher01' })).toBeTruthy()
  expect(screen.getByDisplayValue('我的记录')).toBeTruthy()
})

it('T-33 退出时关闭账号菜单，服务中断仍能看到失败提示', async () => {
  const mock = createMockFetch('success')
  const failed = createMockFetch('unavailable')
  open('/', async (url, init) => (init?.method === 'DELETE' ? failed(url, init) : mock(url, init)))
  fireEvent.click(await screen.findByRole('button', { name: 'researcher01' }))
  const logout = screen.getByRole('button', { name: '退出当前设备' })
  fireEvent.click(logout)
  fireEvent.blur(logout)
  expect((await screen.findByRole('alert')).textContent).toContain('服务暂不可用')
  expect(screen.getByRole('button', { name: '退出当前设备' })).toBeTruthy()
})

it('访客可以检索，进入工作区后提示登录', async () => {
  open('/', createMockFetch('expired'))
  expect(screen.getByRole('search')).toBeTruthy()
  fireEvent.click(await screen.findByRole('link', { name: '工作区' }))
  expect(await screen.findByRole('button', { name: '登录' })).toBeTruthy()
})

it('首次恢复账号不重建已经可用的公开检索页，保留输入且不重复检索', async () => {
  const mock = createMockFetch('success')
  let resume!: () => void
  const ready = new Promise<void>((resolve) => {
    resume = resolve
  })
  const transport = vi.fn<typeof fetch>(async (url, init) => {
    if (url === '/api/v1/sessions/current') await ready
    return mock(url, init)
  })
  open('/', transport)
  await screen.findByRole('link', { name: '开放学术数据的组织与共享' })
  fireEvent.change(screen.getByRole('searchbox'), { target: { value: '未提交的检索词' } })
  resume()
  await screen.findByRole('button', { name: 'researcher01' })
  expect(screen.getByDisplayValue('未提交的检索词')).toBeTruthy()
  expect(
    transport.mock.calls.filter(([url]) => String(url).startsWith('/api/v1/search?')),
  ).toHaveLength(1)
})

it('科研人员不能通过直接访问管理地址查看账号列表', async () => {
  open('/admin/accounts', createMockFetch('success'))
  expect(await screen.findByText('当前账号无权访问此页面')).toBeTruthy()
  expect(screen.queryByRole('table')).toBeNull()
  fireEvent.click(screen.getByRole('link', { name: '进入我的工作区' }))
  expect(await screen.findByRole('heading', { name: '个人门户' })).toBeTruthy()
})

it.each([
  'https://example.invalid',
  '//example.invalid',
  '/\\example.invalid',
  '/a/..//example.invalid',
  '/LOGIN/',
])('忽略不安全或循环的登录返回位置 %s', async (from) => {
  open('/login', createMockFetch('success'), { from })
  expect(await screen.findByRole('search')).toBeTruthy()
})

it('30 天会话超过单次定时器上限，到期前保持原身份，到期后移除工作区内容', async () => {
  vi.useFakeTimers()
  const mock = createMockFetch('success')
  const day = 86_400_000
  const expires_at = new Date(Date.now() + 30 * day).toISOString()
  open('/researcher/works', async (url, init) => {
    const response = await mock(url, init)
    return Response.json({ ...(await response.json()), expires_at }, { headers: response.headers })
  })
  const advance = async (ms: number) => {
    await act(async () => {
      await vi.advanceTimersByTimeAsync(ms)
    })
  }
  await advance(50)
  expect(screen.getByRole('heading', { name: '成果展示' })).toBeTruthy()
  await advance(30 * day - 51)
  expect(screen.getByRole('heading', { name: '成果展示' })).toBeTruthy()
  await advance(30)
  expect(screen.queryByRole('heading', { name: '成果展示' })).toBeNull()
  expect(screen.getByText(/登录已过期/)).toBeTruthy()
})
