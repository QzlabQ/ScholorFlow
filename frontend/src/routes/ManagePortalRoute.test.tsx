import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { MemoryRouter } from 'react-router'
import { createMockFetch } from '@/api/mock'
import { AppRoutes } from './AppRoutes'

const portal = crypto.randomUUID()
const work = '00000000-0000-4000-8000-000000000001'
const root = '/api/v1/portals/' + portal
afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})
function open(works = false, scenario = 'normal') {
  const mock = createMockFetch('success')
  const settings = {
    portal_id: portal,
    version: 4,
    display_text: '个人简介',
    field_policy: { show_orcid: false, show_research_area: true },
  }
  let item = { achievement_id: work, display_text: '代表作一', version: 2, visibility: 'public' }
  const writes: { url: string; body: unknown; key: string | null }[] = []
  let reads = 0
  let delayed = scenario === 'new-delayed-applied'
  vi.stubEnv('VITE_API_MOCK', undefined)
  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    if (url === '/api/v1/sessions/current') {
      const response = await mock(url, init)
      const body = await response.json()
      if (++reads === 1 || scenario !== 'lost') body.account.managed_portal_id = portal
      return Response.json(body, { headers: response.headers })
    }
    if (!url.startsWith(root)) return mock(url, init)
    const headers = new Headers(init?.headers)
    const request_id = headers.get('X-Request-Id')!
    function reply(data: object, status = 200) {
      return Response.json(
        { ...data, request_id, schema_version: '1.0' },
        {
          status,
          headers: {
            'X-Request-Id': request_id,
            'X-Schema-Version': '1.0',
            'Cache-Control': 'no-store',
          },
        },
      )
    }
    if (init?.method === 'GET') {
      if (scenario === 'offline' && writes.length) throw new TypeError()
      if (url.endsWith('/settings')) return reply(settings)
      if (writes.length && delayed) {
        delayed = false
        return reply({ items: [], total: 0, page: 1, page_size: 100, has_next: false })
      }
      const items = scenario.startsWith('new') && !writes.length ? [] : [item]
      return reply({ items, total: items.length, page: 1, page_size: 10, has_next: false })
    }
    const body = JSON.parse(String(init?.body))
    writes.push({ url, body, key: headers.get('Idempotency-Key') })
    if (scenario === 'denied') return reply({ code: 'FORBIDDEN', message: '已失效' }, 403)
    if (['network', 'offline'].includes(scenario) && writes.length === 1) throw new TypeError()
    if (scenario === 'conflict' && writes.length === 1) {
      settings.version++
      settings.field_policy.show_orcid = true
      settings.display_text = '另一设备的介绍'
      item = { ...item, version: 3, display_text: '另一设备的说明' }
      return reply({ code: 'CONFLICT', message: '版本变化', current_version: works ? 3 : 5 }, 409)
    }
    if (url.endsWith('/settings')) {
      settings.version++
      settings.display_text = body.display_text ?? settings.display_text
      settings.field_policy = body.field_policy ?? settings.field_policy
      if (scenario === 'applied') throw new TypeError()
      return reply(settings)
    }
    item = {
      ...item,
      display_text: body.display_text,
      visibility: body.visibility,
      version: body.expected_version + 1,
    }
    if (scenario.endsWith('applied')) throw new TypeError()
    return reply({ item })
  })
  render(
    <MemoryRouter initialEntries={[works ? '/researcher/works' : '/researcher']}>
      <AppRoutes />
    </MemoryRouter>,
  )
  return writes
}
const click = (label: string) => fireEvent.click(screen.getByRole('button', { name: label }))
const fill = async (label: string, value: string) =>
  fireEvent.change(await screen.findByLabelText(label), { target: { value } })
it('字段策略完整替换，不提交未改动的文字', async () => {
  const writes = open()
  fireEvent.click(await screen.findByLabelText('展示 ORCID'))
  click('保存设置')
  await screen.findByText('已保存到本人门户。')
  expect(writes[0]?.body).toEqual({
    expected_version: 4,
    field_policy: { show_orcid: true, show_research_area: true },
  })
})
it('冲突后保留个人介绍，显示另一设备的更新，人工重提不覆盖新策略', async () => {
  const writes = open(false, 'conflict')
  await fill('个人介绍', '我的修改')
  click('保存设置')
  await screen.findByText(/另一设备的介绍/)
  expect(screen.getByLabelText('个人介绍')).toHaveProperty('value', '我的修改')
  expect(screen.getByLabelText('展示 ORCID')).toHaveProperty('checked', true)
  expect(writes).toHaveLength(1)
  click('保存设置')
  await screen.findByText('已保存到本人门户。')
  expect(writes[1]?.body).toEqual({ expected_version: 5, display_text: '我的修改' })
})
it('核实会话时管理权消失，不再提交旧表单', async () => {
  const writes = open(false, 'lost')
  await fill('个人介绍', '不能提交')
  click('保存设置')
  await screen.findByText('尚未获得门户管理权')
  expect(screen.queryByDisplayValue('不能提交')).toBeNull()
  expect(writes).toHaveLength(0)
})
it('服务端撤销权限后隐藏所有编辑内容', async () => {
  open(false, 'denied')
  await fill('个人介绍', '原私人内容')
  click('保存设置')
  await screen.findByText('门户管理权已失效')
  expect(screen.queryByDisplayValue('原私人内容')).toBeNull()
})
it('T-23 仅隐藏本人门户展示项，纠错引用正式版本', async () => {
  const writes = open(true)
  fireEvent.click(await screen.findByText('编辑展示'))
  fireEvent.click(await screen.findByLabelText('仅从本人主页隐藏'))
  expect(screen.getByText('正式资料纠错').getAttribute('href')).toBe(
    '/corrections?target_type=achievement&target_id=' + work + '&expected_version=7',
  )
  click('保存并隐藏')
  await screen.findByText('已从本人主页隐藏该成果。')
  expect(writes[0]?.url).toBe(root + '/items/' + work)
  expect(writes[0]?.body).toEqual({
    expected_version: 2,
    display_text: '代表作一',
    visibility: 'private',
  })
})
it('首次添加代表作使用版本零', async () => {
  const writes = open(true, 'new')
  await fill('成果编号', work)
  click('核对代表作')
  await fill('代表作展示说明', '主要研究成果')
  click('保存展示项')
  await screen.findByText(/已保存展示设置/)
  expect(writes[0]?.body).toEqual({
    expected_version: 0,
    display_text: '主要研究成果',
    visibility: 'public',
  })
})
it('隐藏遇到冲突后沿用最新说明并保留隐藏选择', async () => {
  const writes = open(true, 'conflict')
  fireEvent.click(await screen.findByText('编辑展示'))
  fireEvent.click(await screen.findByLabelText('仅从本人主页隐藏'))
  click('保存并隐藏')
  await screen.findByText(/最新展示项/)
  click('保存并隐藏')
  await screen.findByText('已从本人主页隐藏该成果。')
  expect(writes[1]?.body).toEqual({
    expected_version: 3,
    visibility: 'private',
    display_text: '另一设备的说明',
  })
})
it('响应丢失后显式重试保持请求键与内容', async () => {
  const writes = open(false, 'network')
  await fill('个人介绍', '简介')
  click('保存设置')
  fireEvent.click(await screen.findByText('重试原请求'))
  await screen.findByText('已保存到本人门户。')
  expect(writes[0]?.key).toBeTruthy()
  expect(writes[1]).toEqual(writes[0])
})
it('设置已生效但回执丢失时显示实际版本', async () => {
  const writes = open(false, 'applied')
  await fill('个人介绍', '新版简介')
  click('保存设置')
  await screen.findByText(/当前服务器内容.*新版简介/)
  expect(screen.queryByText('重试原请求')).toBeNull()
  expect(writes).toHaveLength(1)
})
it('隐藏已生效后核对实际可见性', async () => {
  open(true, 'applied')
  fireEvent.click(await screen.findByText('编辑展示'))
  fireEvent.click(await screen.findByLabelText('仅从本人主页隐藏'))
  click('保存并隐藏')
  await screen.findByText(/最新展示项.*隐藏/)
  expect(screen.queryByText('重试原请求')).toBeNull()
})
it('首次添加回执丢失后按成果编号核对', async () => {
  open(true, 'new-applied')
  await fill('成果编号', work)
  click('核对代表作')
  await fill('代表作展示说明', '新成果')
  click('保存展示项')
  await screen.findByText(/最新展示项.*新成果/)
  expect(screen.queryByText('重试原请求')).toBeNull()
})
it('无法核对时禁止保存和重放', async () => {
  open(false, 'offline')
  await fill('个人介绍', '离线')
  click('保存设置')
  await screen.findByText('重新核对')
  expect(screen.queryByText('重试原请求')).toBeNull()
  expect(screen.getByText('保存设置').closest('fieldset')?.disabled).toBe(true)
})
it('首次添加回执丢失且查询暂为空时只能核对，延迟读到展示项后不重发', async () => {
  const writes = open(true, 'new-delayed-applied')
  await fill('成果编号', work)
  click('核对代表作')
  await fill('代表作展示说明', '延迟可见')
  click('保存展示项')
  const check = await screen.findByText('重新核对')
  expect(screen.queryByText('重试原请求')).toBeNull()
  expect(screen.getByText('保存展示项').closest('fieldset')?.disabled).toBe(true)
  fireEvent.click(check)
  await screen.findByText(/最新展示项.*延迟可见/)
  expect(writes).toHaveLength(1)
})
