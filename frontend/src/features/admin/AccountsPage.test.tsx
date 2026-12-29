import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { components } from '@/api/generated/schema'
import { AppRoutes } from '@/routes/AppRoutes'
import type { Profile, Role } from './accounts'

type Schema = components['schemas']
type Payload = Partial<
  Schema['AdminCreateAccount'] & Schema['ResetPassword'] & Schema['AccountAccess']
>
const accounts = '/api/v1/admin/accounts'
const target = crypto.randomUUID()
const detail = accounts + '/' + target
const dialog = HTMLDialogElement.prototype
const { showModal, close } = dialog

beforeEach(() => {
  vi.stubEnv('VITE_API_MOCK', undefined)
  dialog.showModal = function () {
    this.open = true
  }
  dialog.close = function () {
    this.open = false
  }
})

afterEach(() => {
  cleanup()
  Object.assign(dialog, { showModal, close })
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
})

// 只替换传输层，保留应用的会话恢复、权限路由和接口响应校验。
function open(
  role: Role = 'admin',
  failures: ('offline' | 'conflict' | 'last-admin')[] = [],
  options: { total?: number; self?: boolean } = {},
) {
  const session = {
    account: {
      account_id: options.self ? target : crypto.randomUUID(),
      login_name: 'operator',
      roles: [role],
    },
    expires_at: new Date(Date.now() + 7200000).toISOString(),
  }
  let account: Profile = {
    account_id: target,
    login_name: options.self ? 'operator' : 'reader79',
    display_name: '李老师',
    roles: options.self ? ['admin'] : ['researcher'],
    enabled: true,
    version: 3,
  }
  const reads: URL[] = []
  const writes: { path: string; method: string; key: string | null; body: unknown }[] = []
  const csrf = crypto.randomUUID()
  const transport: typeof fetch = async (input, init) => {
    const url = new URL(String(input), location.origin)
    const path = url.pathname
    const headers = new Headers(init?.headers)
    const request_id = headers.get('X-Request-Id') ?? ''
    function reply(data: object, status = 200) {
      return Response.json(
        { request_id, schema_version: '1.0', ...data },
        {
          status,
          headers: {
            'X-Request-Id': request_id,
            'X-Schema-Version': '1.0',
            'Cache-Control': 'no-store',
            ...(status === 401 ? { 'WWW-Authenticate': 'Session realm="ScholarFlow"' } : {}),
            ...(status === 201 ? { Location: accounts + '/' + account.account_id } : {}),
          },
        },
      )
    }
    if (path === '/api/v1/sessions/current') {
      if (options.self && !account.enabled)
        return reply({ code: 'UNAUTHENTICATED', message: '请登录' }, 401)
      return reply(session)
    }
    if (path === '/api/v1/sessions/csrf') return reply({ csrf_token: csrf })
    const method = init?.method ?? 'GET'
    if (method === 'GET') {
      reads.push(url)
      if (!session.account.roles.includes('admin'))
        return reply({ code: 'FORBIDDEN', message: '没有管理权限' }, 403)
      if (path === accounts) {
        const total =
          (options.total ?? 1) -
          (url.searchParams.get('enabled') === 'true' && !account.enabled ? 1 : 0)
        const page = Number(url.searchParams.get('page'))
        const items = (page - 1) * 20 < total ? [account] : []
        return reply({ items, page, page_size: 20, total })
      }
      if (path === accounts + '/' + account.account_id) return reply({ account })
      throw new Error(path)
    }
    if (headers.get('X-CSRF-Token') !== csrf) throw new Error('防伪值不匹配')
    const body: Payload = JSON.parse(String(init?.body))
    writes.push({ method, path, key: headers.get('Idempotency-Key'), body })
    const failure = failures.shift()
    if (failure === 'offline') throw new TypeError('网络中断')
    if (failure === 'last-admin') return reply({ code: 'CONFLICT', message: '须保留管理员' }, 409)
    if (failure === 'conflict') {
      account = { ...account, display_name: '最新姓名', version: 5 }
      if (options.total) account.enabled = false
      return reply({ code: 'CONFLICT', message: '版本冲突', current_version: 5 }, 409)
    }
    if (method === 'POST') {
      account = {
        ...account,
        account_id: crypto.randomUUID(),
        login_name: body.login_name ?? '',
        display_name: body.display_name ?? body.login_name ?? '',
        version: 1,
      }
      return reply({ account }, 201)
    }
    account = { ...account, version: account.version + 1 }
    if (method === 'PUT') return reply({ account_id: target, version: account.version })
    account = {
      ...account,
      enabled: body.enabled ?? account.enabled,
      roles: body.roles ?? account.roles,
    }
    return reply({ account })
  }
  vi.stubGlobal('fetch', transport)
  render(
    <MemoryRouter initialEntries={['/admin/accounts']}>
      <AppRoutes />
    </MemoryRouter>,
  )
  return { reads, writes, session }
}

async function click(name: string) {
  fireEvent.click(await screen.findByRole('button', { name }))
}

function fill(label: string, value: string) {
  fireEvent.change(screen.getByLabelText(label), { target: { value } })
}

it.each(['researcher', 'reviewer', 'collector'] as const)(
  '%s 无账号管理入口，直接访问也不请求账号资料',
  async (role) => {
    const { reads, writes } = open(role)
    await screen.findByText('当前账号无权访问此页面')
    fireEvent.click(screen.getByRole('link', { name: '进入我的工作区' }))
    await screen.findByRole('heading', { name: role === 'researcher' ? '个人门户' : '管理工作台' })
    if (role === 'collector') expect(screen.getByRole('link', { name: '来源与导入' })).toBeTruthy()
    expect(screen.queryByRole('link', { name: '账号管理' })).toBeNull()
    expect([...reads, ...writes]).toHaveLength(0)
  },
)

it('按姓名和状态筛选，再按账号编号读取详情', async () => {
  const { reads } = open()
  await screen.findByRole('button', { name: 'reader79' })
  fill('登录名或显示名', '李老师')
  const enabled = screen.getByRole<HTMLOptionElement>('option', { name: '已启用' })
  fill('账号状态', enabled.value)
  await click('查询')
  await waitFor(() =>
    expect(
      reads.find((url) => url.searchParams.get('q') === '李老师')?.searchParams.get('enabled'),
    ).toBe('true'),
  )
  await click('reader79')
  await screen.findByRole('button', { name: '停用账号' })
  expect(reads.some((url) => url.pathname === detail)).toBe(true)
})

it.each(['首次提交', '断网重试'])(
  'T-34 %s遇到版本冲突，重新确认后以新键和新版本停用',
  async (step) => {
    const retry = step === '断网重试'
    const { reads, writes } = open('admin', retry ? ['offline', 'conflict'] : ['conflict'])
    await click('reader79')
    await click('停用账号')
    const prompt = await screen.findByRole('alertdialog')
    expect(prompt.textContent).toContain('设备')
    expect(writes).toHaveLength(0)
    fireEvent.click(within(prompt).getByRole('button', { name: '确认停用' }))
    if (retry) await click('重试本次提交')
    await screen.findAllByText('最新姓名')
    expect(reads.filter((url) => url.pathname === detail).length).toBeGreaterThanOrEqual(2)
    expect(writes).toHaveLength(retry ? 2 : 1)
    if (retry) expect(writes[1]).toEqual(writes[0])
    expect(screen.queryByRole('button', { name: '重试本次提交' })).toBeNull()
    expect(writes[0]).toMatchObject({
      method: 'PATCH',
      path: detail,
      body: { enabled: false, expected_version: 3 },
    })
    await click('停用账号')
    await click('确认停用')
    await screen.findByRole('button', { name: '启用账号' })
    const confirmed = writes.at(-1)
    expect(confirmed?.body).toEqual({ enabled: false, expected_version: 5 })
    expect(writes[0]?.key).toBeTruthy()
    expect(confirmed?.key).toBeTruthy()
    expect(confirmed?.key).not.toBe(writes[0]?.key)
  },
)

it('另一名管理员先处理末页唯一账号后，自动返回仍有结果的页码', async () => {
  const { reads } = open('admin', ['conflict'], { total: 21 })
  await screen.findByRole('table')
  fill('账号状态', 'true')
  await click('查询')
  await click('下一页')
  await click('reader79')
  await click('停用账号')
  await click('确认停用')
  await screen.findAllByText('最新姓名')
  await waitFor(() =>
    expect(
      reads
        .filter((url) => url.pathname === accounts && url.searchParams.get('enabled') === 'true')
        .map((url) => url.searchParams.get('page')),
    ).toEqual(['1', '2', '2', '1']),
  )
  expect(screen.getByRole('button', { name: 'reader79' })).toBeTruthy()
})

it('读取详情时失去管理权限，撤下之前可见的列表', async () => {
  const { session, writes } = open()
  const row = await screen.findByRole('button', { name: 'reader79' })
  session.account.roles = ['researcher']
  fireEvent.click(row)
  await screen.findByText('当前账号无权访问此页面')
  expect(screen.queryByText('reader79')).toBeNull()
  expect(writes).toHaveLength(0)
})

it('T-34 最后一名管理员停用本人失败时显示限制，保留原状态', async () => {
  const { writes } = open('admin', ['last-admin'], { self: true })
  const table = await screen.findByRole('table')
  fireEvent.click(within(table).getByRole('button', { name: 'operator' }))
  await click('停用账号')
  expect((await screen.findByRole('alertdialog')).textContent).toContain('包括本机')
  await click('确认停用')
  await screen.findByText(/保留至少一名启用的管理员/)
  expect(screen.getByRole('button', { name: '停用账号' })).toBeTruthy()
  expect(writes).toHaveLength(1)
})

it('停用本人后重新核实会话并返回登录页', async () => {
  open('admin', [], { self: true })
  const table = await screen.findByRole('table')
  fireEvent.click(within(table).getByRole('button', { name: 'operator' }))
  await click('停用账号')
  await click('确认停用')
  await screen.findByRole('form', { name: '登录' })
  expect(screen.queryByRole('table')).toBeNull()
})

it('T-34 调整角色时只提交目标角色与核对过的版本', async () => {
  const { writes } = open()
  await click('reader79')
  await click('调整角色')
  fireEvent.click(screen.getByRole('checkbox', { name: '审核人' }))
  await click('保存角色')
  expect((await screen.findByRole('alertdialog')).textContent).toContain('设备')
  await click('确认调整')
  await waitFor(() => expect(writes).toHaveLength(1))
  expect(writes[0]?.body).toEqual({ roles: ['researcher', 'reviewer'], expected_version: 3 })
})

it('T-34 确认前失去管理权限，撤下账号信息并中止写入', async () => {
  const { session, writes } = open()
  await click('reader79')
  await click('停用账号')
  session.account.roles = ['researcher']
  await click('确认停用')
  await screen.findByText('当前账号无权访问此页面')
  expect(screen.queryByText('reader79')).toBeNull()
  expect(writes).toHaveLength(0)
})

it('T-33 密码重置告知设备影响，取消不提交，再确认后清除密码', async () => {
  const { writes } = open()
  await click('reader79')
  await click('重置密码')
  const password = crypto.randomUUID()
  fill('新密码', password)
  fill('确认密码', password)
  await click('重置密码')
  const prompt = await screen.findByRole('alertdialog')
  expect(prompt.textContent).toContain('设备')
  expect(prompt.textContent?.includes(password)).toBe(false)
  fireEvent.click(within(prompt).getByRole('button', { name: '取消' }))
  expect(writes).toHaveLength(0)
  await click('重置密码')
  await click('确认重置')
  await waitFor(() => expect(writes).toHaveLength(1))
  expect(writes[0]).toMatchObject({
    method: 'PUT',
    path: detail + '/password',
    body: { expected_version: 3, new_password: password },
  })
  await waitFor(() => expect(screen.queryByLabelText('新密码')).toBeNull())
})

it('管理员创建科研人员账号后仍保持自己的登录身份', async () => {
  const { writes } = open()
  await click('新建账号')
  const password = crypto.randomUUID()
  fill('登录名', 'newreader')
  fill('初始密码', password)
  fill('确认密码', password)
  await click('创建账号')
  expect(writes).toHaveLength(0)
  await click('确认创建')
  await screen.findAllByText('newreader')
  expect(writes[0]).toMatchObject({
    method: 'POST',
    path: accounts,
    body: { login_name: 'newreader', password, roles: ['researcher'] },
  })
  expect(screen.getByRole('button', { name: 'operator' })).toBeTruthy()
  expect(screen.queryByLabelText('初始密码')).toBeNull()
})
