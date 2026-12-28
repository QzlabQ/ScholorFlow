import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createMockFetch } from '@/api/mock'
import type { components } from '@/api/generated/schema'
import { AppRoutes } from './AppRoutes'

const source: components['schemas']['SourceConfig'] = {
  source_id: '00000000-0000-4000-8000-000000000123',
  config_version: 'v1',
  source_name: '学校目录',
  endpoint: '文件导入，学校目录',
  license_note: '公开元数据',
  enabled: true,
  min_interval_ms: 1500,
  verified_at: '2026-01-01T02:00:00Z',
}
const importId = '00000000-0000-4000-8000-000000000456'
const receipt = { source_id: source.source_id, import_id: importId, size_bytes: 4 }
const base = '/api/v1/sources'
const path = base + '/' + source.source_id
const file = new File(['a\nb\n'], 'works.csv', { type: 'text/csv' })
type ResponseSpec = { status?: number; body: object; location?: string }
function open(role: string, serve?: (url: URL, init: RequestInit) => ResponseSpec | undefined) {
  const mock = createMockFetch('success')
  vi.stubEnv('VITE_API_MOCK', undefined)
  vi.stubGlobal('fetch', async (input: string, init: RequestInit) => {
    if (input.startsWith('/api/v1/sessions/')) {
      const response = await mock(input, init)
      if (!input.endsWith('/current')) return response
      const session = await response.json()
      session.account.roles = [role]
      return Response.json(session, { headers: response.headers })
    }
    const url = new URL(input, 'https://example.invalid')
    const request_id = new Headers(init.headers).get('X-Request-Id')!
    const spec = serve?.(url, init)
    const body =
      spec?.body ??
      (url.pathname === base
        ? { items: [source], page: 1, page_size: 20, total: 1, has_next: false }
        : { source })
    return Response.json(
      { ...body, request_id, schema_version: '1.0' },
      {
        status: spec?.status ?? 200,
        headers: {
          'X-Request-Id': request_id,
          'X-Schema-Version': '1.0',
          'Cache-Control': 'no-store',
          ...(spec?.location && { Location: spec.location }),
        },
      },
    )
  })
  render(
    <MemoryRouter initialEntries={['/admin/sources']}>
      <AppRoutes />
    </MemoryRouter>,
  )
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
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})
function click(name: string) {
  fireEvent.click(screen.getByRole('button', { name }))
}
function fill(label: string, value: string) {
  fireEvent.change(screen.getByLabelText(label), { target: { value } })
}
async function view() {
  await screen.findByText('学校目录')
  click('查看学校目录')
  await screen.findByText('当前来源')
}
function choose(candidate = file) {
  fireEvent.change(screen.getByLabelText('选择文件'), { target: { files: [candidate] } })
}

it('非采集人员不能查询来源', async () => {
  const handler = vi.fn()
  open('researcher', handler)
  await screen.findByText('当前账号无权访问此页面')
  expect(handler).not.toHaveBeenCalled()
})

it('管理员登记时必须先确认许可，不能把凭据放进入口', async () => {
  const writes: unknown[] = []
  open('admin', (_, init) => {
    if (init.method === 'POST') {
      writes.push(JSON.parse(String(init.body)))
      return { status: 201, location: path, body: { source } }
    }
  })
  await screen.findByText('学校目录')
  click('登记来源')
  fill('来源名称', source.source_name)
  fill('读取入口', 'https://example.org/works?api_key=example')
  fill('许可说明', source.license_note)
  fireEvent.click(screen.getByLabelText('启用来源'))
  click('登记来源')
  expect(screen.getByRole('alert').textContent).toContain('核验时间')
  fill('许可核验时间（本地时间）', '2025-01-01T12:00')
  click('登记来源')
  expect(screen.getByRole('alert').textContent).toContain('密钥')
  expect(writes).toHaveLength(0)
  fill('读取入口', source.endpoint)
  click('登记来源')
  click('确认登记来源')
  await screen.findByText(/已保存/)
  expect(writes).toEqual([
    {
      source_name: source.source_name,
      endpoint: source.endpoint,
      license_note: source.license_note,
      enabled: true,
      min_interval_ms: 1000,
      verified_at: new Date('2025-01-01T12:00').toISOString(),
    },
  ])
})

it.each([true, false])(
  '管理员停用时传入原配置版本，冲突时重新读取。冲突为 %s',
  async (conflict) => {
    let current = source
    const writes: unknown[] = []
    open('admin', (_, init) => {
      if (init.method === 'PUT') {
        writes.push(JSON.parse(String(init.body)))
        current = { ...source, config_version: 'v2', enabled: conflict }
        if (conflict) return { status: 409, body: { code: 'CONFLICT', message: '配置冲突' } }
      }
      if (current !== source) return { body: { source: current } }
    })
    await view()
    click('修改配置与启停')
    fireEvent.click(screen.getByLabelText('启用来源'))
    click('停用来源')
    click('确认停用来源')
    if (conflict) {
      await screen.findByText(/配置版本已变化/)
      expect(screen.queryByText(/已保存/)).toBeNull()
      click('重新读取')
    } else await screen.findByText(/已保存/)
    await screen.findByText('v2')
    expect(writes).toEqual([
      {
        source_name: source.source_name,
        license_note: source.license_note,
        endpoint: source.endpoint,
        enabled: false,
        min_interval_ms: 1500,
        verified_at: source.verified_at,
        expected_config_version: 'v1',
      },
    ])
    if (!conflict) expect(screen.queryByLabelText('选择文件')).toBeNull()
  },
)

it('采集人员按启用状态筛选，上传前核对来源并阻止空文件、错误类型和超限文件', async () => {
  const reads: string[] = []
  const writes: string[] = []
  open('collector', (url, init) => {
    if (url.pathname === base) reads.push(url.search)
    if (init.method === 'POST') {
      writes.push(url.pathname)
      return { status: 201, location: path + '/imports/' + importId, body: receipt }
    }
  })
  await screen.findByText('学校目录')
  expect(screen.queryByText('登记来源')).toBeNull()
  fill('启用状态', 'enabled')
  await view()
  expect(reads.at(-1)).toContain('enabled=true')
  expect(screen.queryByText('修改配置与启停')).toBeNull()
  choose(new File([], 'empty.csv'))
  expect(screen.getByRole('alert').textContent).toContain('为空')
  choose(new File(['x'], 'bad.txt'))
  expect(screen.getByRole('alert').textContent).toContain('.jsonl')
  const big = new File(['x'], 'big.csv')
  Object.defineProperty(big, 'size', { value: 52428801 })
  choose(big)
  expect(screen.getByRole('alert').textContent).toContain('50 MiB')
  expect(screen.getByRole('button', { name: '上传文件' }).hasAttribute('disabled')).toBe(true)
  choose()
  click('上传文件')
  expect(screen.getByRole('alertdialog').textContent).toContain(source.source_id)
  click('取消')
  expect(writes).toHaveLength(0)
  click('上传文件')
  click('确认上传')
  await screen.findByText(/已确认文件属于/)
  expect(screen.getByText('文件编号 ' + importId)).toBeTruthy()
  expect(writes).toEqual([path + '/imports'])
})

it('选好文件后许可发生变化，重新核对，不发送附件', async () => {
  let reads = 0
  const writes: unknown[] = []
  open('admin', (url, init) => {
    if (init.method !== 'GET') writes.push(init.body)
    if (url.pathname === path && ++reads > 1)
      return { body: { source: { ...source, enabled: false, config_version: 'v2' } } }
  })
  await view()
  choose()
  click('上传文件')
  click('确认上传')
  await screen.findByText(/来源已停用或许可已变化/)
  expect(writes).toHaveLength(0)
  click('重新核对来源')
  await screen.findByText('v2')
  expect(screen.queryByLabelText('选择文件')).toBeNull()
})

it('只在来源、编号都匹配时展示已有文件', async () => {
  let count = 0
  open('collector', (url) => {
    if (url.pathname === path + '/imports/' + importId)
      return { body: ++count === 1 ? { ...receipt, source_id: importId } : receipt }
  })
  await view()
  fill('核对已有文件编号', importId)
  click('核对归属')
  await screen.findByText(/文件与当前来源不匹配/)
  expect(screen.queryByText(/已确认文件属于/)).toBeNull()
  click('核对归属')
  await screen.findByText('文件大小 4 字节')
})

it('修改已启用来源后重新读取当前许可和版本', async () => {
  let current = source
  const edits: unknown[] = []
  open('admin', (url, init) => {
    if (url.pathname !== path) return
    if (init.method === 'PUT') {
      const body = JSON.parse(String(init.body))
      edits.push(body)
      current = { ...source, license_note: body.license_note, config_version: 'v3' }
    }
    return { body: { source: current } }
  })
  await view()
  click('修改配置与启停')
  fill('许可说明', '授权范围变更，仅使用公开目录')
  click('替换配置')
  click('确认替换配置')
  await screen.findByText('v3')
  expect(screen.getByText('授权范围变更，仅使用公开目录')).toBeTruthy()
  expect(edits).toEqual([
    expect.objectContaining({
      expected_config_version: 'v1',
      enabled: true,
      license_note: '授权范围变更，仅使用公开目录',
    }),
  ])
})

it('上传回执属于其他来源时不能报成功', async () => {
  open('collector', (url) => {
    if (url.pathname === path + '/imports')
      return {
        status: 201,
        location: path + '/imports/' + importId,
        body: { ...receipt, source_id: importId },
      }
  })
  await view()
  choose()
  click('上传文件')
  click('确认上传')
  await screen.findByRole('alert')
  expect(screen.queryByText(/已确认文件属于/)).toBeNull()
})

it('响应丢失后重发原文件及去重键', async () => {
  const writes: { key: string | null; name: string }[] = []
  open('admin', (url, init) => {
    if (url.pathname === path + '/imports') {
      const uploaded = (init.body as FormData).get('file') as File
      writes.push({ key: new Headers(init.headers).get('Idempotency-Key'), name: uploaded.name })
      if (writes.length === 1) throw new TypeError('offline')
      return { status: 201, location: path + '/imports/' + importId, body: receipt }
    }
  })
  await view()
  choose()
  click('上传文件')
  click('确认上传')
  await screen.findByText('重试原上传')
  click('重试原上传')
  click('确认上传')
  await screen.findByText(/已确认文件属于/)
  expect(writes).toHaveLength(2)
  expect(writes[0]).toEqual({ key: expect.any(String), name: 'works.csv' })
  expect(writes[1]).toEqual(writes[0])
})
