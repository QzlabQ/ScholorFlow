import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createAppClient } from '@/app/api'
import { AppRoutes } from './AppRoutes'

beforeEach(() => {
  vi.stubGlobal('fetch', vi.fn<typeof fetch>().mockRejectedValue(new Error('测试禁止访问网络')))
})

afterEach(() => {
  cleanup()
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
})

function openPreview(mode: string | undefined) {
  vi.stubEnv('VITE_API_MOCK', mode)
  render(
    <MemoryRouter initialEntries={['/dev/api']}>
      <AppRoutes />
    </MemoryRouter>,
  )
}

it.each([
  [true, undefined],
  [false, 'success'],
] as const)('未启用模拟或非开发环境时隐藏演示页（DEV=%s）', (dev, mode) => {
  vi.stubEnv('DEV', dev)
  openPreview(mode)
  expect(screen.getByRole('heading', { name: '找不到这个页面' })).toBeTruthy()
  expect(screen.queryByRole('textbox')).toBeNull()
  expect(fetch).not.toHaveBeenCalled()
})

it.each([
  ['success', '已保存第 2 版。', false],
  ['expired', '登录已失效，请重新登录。', true],
  ['unavailable', '服务暂不可用，请稍后重试。', false],
] as const)('%s 场景在本地提交并显示处理结果', async (mode, message, disabled) => {
  openPreview(mode)
  const save = screen.getByRole('button', { name: '保存修改' })
  fireEvent.click(save)
  expect(await screen.findByText(message)).toBeTruthy()
  expect(save.hasAttribute('disabled')).toBe(disabled)
  expect(fetch).not.toHaveBeenCalled()
})

it('版本冲突时保留输入并读取最新名称，用户核对后才保存第 3 版', async () => {
  openPreview('conflict')
  const input = screen.getByRole('textbox', { name: '显示名称' })
  fireEvent.change(input, { target: { value: '我的修改' } })
  fireEvent.click(screen.getByRole('button', { name: '保存修改' }))
  const confirm = await screen.findByRole('button', { name: '已核对，保存我的修改' })
  expect(screen.getByRole('status').textContent).toContain('第 2 版中的名称为“模拟研究员”')
  expect(screen.getByDisplayValue('我的修改')).toBe(input)
  expect(screen.queryByText(/已保存/)).toBeNull()
  fireEvent.click(confirm)
  expect(await screen.findByText('已保存第 3 版。')).toBeTruthy()
  expect(screen.queryByText(/第 2 版中的名称/)).toBeNull()
  expect(screen.getByDisplayValue('我的修改')).toBe(input)
  expect(fetch).not.toHaveBeenCalled()
})

it('拒绝未知模拟场景，避免误发到默认接口', () => {
  vi.stubEnv('VITE_API_MOCK', 'unknown')
  expect(() => createAppClient()).toThrow(/VITE_API_MOCK/)
  expect(fetch).not.toHaveBeenCalled()
})

it('未选择模拟场景时使用默认同源传输', async () => {
  vi.stubEnv('VITE_API_MOCK', undefined)
  await expect(createAppClient().get('/sessions/current')).rejects.toMatchObject({
    code: 'NETWORK_ERROR',
  })
  expect(fetch).toHaveBeenCalledWith(
    '/api/v1/sessions/current',
    expect.objectContaining({
      method: 'GET',
      mode: 'same-origin',
    }),
  )
})
