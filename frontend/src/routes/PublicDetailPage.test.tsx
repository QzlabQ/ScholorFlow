import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createMockFetch } from '@/api/mock'
import { AppRoutes } from './AppRoutes'

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

beforeEach(() => {
  vi.stubGlobal('fetch', createMockFetch('success'))
  vi.spyOn(window, 'scrollTo').mockImplementation(() => undefined)
})

function openPage(path: string) {
  render(
    <MemoryRouter initialEntries={[path]}>
      <AppRoutes />
    </MemoryRouter>,
  )
}

it('展示成果作者顺序、出处和公开资料关联，并保留检索条件返回', async () => {
  const previousScroll = Object.getOwnPropertyDescriptor(window, 'scrollY')
  Object.defineProperty(window, 'scrollY', { configurable: true, value: 480 })
  try {
    openPage('/?page=2&page_size=1&snapshot_token=00000000-0000-4000-8000-000000000099')
    await waitFor(() =>
      expect(screen.getByRole('link', { name: '开放学术数据的组织与共享' })).toBeTruthy(),
    )
    fireEvent.click(screen.getByRole('link', { name: '开放学术数据的组织与共享' }))
    await waitFor(() =>
      expect(screen.getByRole('heading', { name: '开放学术数据的组织与共享' })).toBeTruthy(),
    )
    const authors = screen.getAllByRole('list')[0]?.textContent ?? ''
    expect(authors).toContain('林晓宁')
    expect(
      screen.getByRole('link', { name: '检索林晓宁的公开成果' }).getAttribute('href'),
    ).toContain('author_id=00000000-0000-4000-8000-000000000011')
    expect(screen.getByText('模拟公开名录')).toBeTruthy()
    fireEvent.click(screen.getAllByRole('link', { name: '成果检索' }).at(-1)!)
    await waitFor(() => expect(screen.getByRole('search')).toBeTruthy())
    expect(screen.getByText(/第 2 页/)).toBeTruthy()
    expect(window.scrollTo).toHaveBeenCalledWith(0, 480)
  } finally {
    if (previousScroll) Object.defineProperty(window, 'scrollY', previousScroll)
    else Reflect.deleteProperty(window, 'scrollY')
  }
})

it('缺失或受保护字段显示说明，关联机构可继续查看', async () => {
  openPage('/scholar-records/00000000-0000-4000-8000-000000000012')
  await waitFor(() => expect(screen.getByRole('heading', { name: '陈之远' })).toBeTruthy())
  expect(screen.getAllByText('未公开或未提供').length).toBeGreaterThan(0)
  expect(screen.queryByRole('heading', { name: '个人门户' })).toBeNull()
})

it('机构详情可进入上级机构并检索本机构成果', async () => {
  openPage('/institutions/00000000-0000-4000-8000-000000000022')
  await waitFor(() => expect(screen.getByRole('heading', { name: '海岚研究院' })).toBeTruthy())
  expect(screen.getByRole('link', { name: '机构资料纠错' }).getAttribute('href')).toBe(
    '/corrections?target_type=institution&target_id=00000000-0000-4000-8000-000000000022&expected_version=2',
  )
  fireEvent.click(screen.getByRole('link', { name: '查看上级机构' }))
  await waitFor(() => expect(screen.getByRole('heading', { name: '青禾大学' })).toBeTruthy())
  fireEvent.click(screen.getByRole('link', { name: '检索该机构的公开成果' }))
  await waitFor(() => expect(screen.getByRole('search')).toBeTruthy())
  expect(screen.getByRole('tab', { name: '成果' }).getAttribute('aria-selected')).toBe('true')
})

it('学者详情提供该学者的公开成果检索入口', async () => {
  openPage('/scholar-records/00000000-0000-4000-8000-000000000011')
  await waitFor(() => expect(screen.getByRole('heading', { name: '林晓宁' })).toBeTruthy())
  expect(screen.getByRole('link', { name: '查看个人门户' }).getAttribute('href')).toBe(
    '/scholars/00000000-0000-4000-8000-000000000031',
  )
  fireEvent.click(screen.getByRole('link', { name: '检索该学者的公开成果' }))
  await waitFor(() => expect(screen.getByRole('search')).toBeTruthy())
  await waitFor(() => expect(screen.getAllByRole('article')).toHaveLength(2))
})

it('404 时隐藏详情内容并提供返回检索', async () => {
  openPage('/achievements/00000000-0000-4000-8000-000000000099')
  await waitFor(() => expect(screen.getByText(/不存在、已隐藏或已撤回/)).toBeTruthy())
  expect(screen.queryByRole('heading', { name: '面向学术文献的知识图谱构建与检索方法' })).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: '返回检索' }))
  await waitFor(() => expect(screen.getByRole('search')).toBeTruthy())
})
