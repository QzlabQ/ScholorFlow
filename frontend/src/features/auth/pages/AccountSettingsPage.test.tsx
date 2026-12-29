import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { createMockFetch } from '@/api/mock'
import { AppRoutes } from '@/routes/AppRoutes'
import { MemoryRouter } from 'react-router'

const profile = {
  account_id: '00000000-0000-4000-8000-000000000001',
  login_name: 'researcher01',
  roles: ['researcher'],
  display_name: '模拟研究员',
  email: 'reader@example.org',
  institution_name: '青禾大学',
  enabled: true,
  version: 1,
}

function response(
  init: RequestInit | undefined,
  body: object,
  status = 200,
  extraHeaders: Record<string, string> = {},
) {
  const requestId = new Headers(init?.headers).get('X-Request-Id')!
  return Response.json(
    { request_id: requestId, schema_version: '1.0', ...body },
    {
      status,
      headers: {
        'X-Request-Id': requestId,
        'X-Schema-Version': '1.0',
        'Cache-Control': 'no-store',
        ...extraHeaders,
      },
    },
  )
}

function openAccountPage(handler: typeof fetch) {
  vi.stubGlobal('fetch', handler)
  render(
    <MemoryRouter initialEntries={['/researcher/account']}>
      <AppRoutes />
    </MemoryRouter>,
  )
}

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

it('原密码错误时清除原密码输入但保留新密码，不误判为会话失效', async () => {
  const mock = createMockFetch('success')
  openAccountPage(async (input, init) => {
    const url = new URL(input instanceof Request ? input.url : String(input), 'https://local.test')
    if (url.pathname === '/api/v1/accounts/me' && init?.method === 'GET')
      return response(init, { account: profile })
    if (url.pathname === '/api/v1/accounts/me/password')
      return response(init, { code: 'UNAUTHENTICATED', message: '原密码不正确' }, 401, {
        'WWW-Authenticate': 'Session realm="ScholarFlow"',
      })
    return mock(input, init)
  })

  const currentPassword = await screen.findByLabelText('原密码')
  const newPassword = screen.getByLabelText('新密码')
  fireEvent.change(currentPassword, { target: { value: 'wrong-password' } })
  fireEvent.change(newPassword, { target: { value: 'new-password-123' } })
  fireEvent.change(screen.getByLabelText('再次输入新密码'), {
    target: { value: 'new-password-123' },
  })
  fireEvent.click(screen.getByRole('button', { name: '更改密码并退出设备' }))

  expect((await screen.findByRole('alert')).textContent).toContain('原密码不正确')
  expect(currentPassword).toHaveProperty('value', '')
  expect(newPassword).toHaveProperty('value', 'new-password-123')
  expect(screen.getByRole('heading', { name: '个人资料与账号安全' })).toBeTruthy()
})

it('密码限流时显示服务端 Retry-After 并禁用重试', async () => {
  const mock = createMockFetch('success')
  openAccountPage(async (input, init) => {
    const url = new URL(input instanceof Request ? input.url : String(input), 'https://local.test')
    if (url.pathname === '/api/v1/accounts/me' && init?.method === 'GET')
      return response(init, { account: profile })
    if (url.pathname === '/api/v1/accounts/me/password')
      return response(init, { code: 'RATE_LIMITED', message: '请求过于频繁' }, 429, {
        'Retry-After': '30',
      })
    return mock(input, init)
  })

  fireEvent.change(await screen.findByLabelText('原密码'), {
    target: { value: 'wrong-password' },
  })
  fireEvent.change(screen.getByLabelText('新密码'), {
    target: { value: 'new-password-123' },
  })
  fireEvent.change(screen.getByLabelText('再次输入新密码'), {
    target: { value: 'new-password-123' },
  })
  fireEvent.click(screen.getByRole('button', { name: '更改密码并退出设备' }))

  expect((await screen.findByRole('status')).textContent).toContain('请等待 30 秒后再试。')
  expect(
    (screen.getByRole('button', { name: '更改密码并退出设备' }) as HTMLButtonElement).disabled,
  ).toBe(true)
})

it('改密成功后清空表单会话并回到登录页', async () => {
  const mock = createMockFetch('success')
  openAccountPage(async (input, init) => {
    const url = new URL(input instanceof Request ? input.url : String(input), 'https://local.test')
    if (url.pathname === '/api/v1/accounts/me' && init?.method === 'GET')
      return response(init, { account: profile })
    if (url.pathname === '/api/v1/accounts/me/password')
      return response(init, { account_id: profile.account_id, version: 2 })
    return mock(input, init)
  })

  fireEvent.change(await screen.findByLabelText('原密码'), {
    target: { value: 'current-password' },
  })
  fireEvent.change(screen.getByLabelText('新密码'), {
    target: { value: 'new-password-123' },
  })
  fireEvent.change(screen.getByLabelText('再次输入新密码'), {
    target: { value: 'new-password-123' },
  })
  fireEvent.click(screen.getByRole('button', { name: '更改密码并退出设备' }))

  expect(await screen.findByRole('heading', { name: '登录 ScholarFlow' })).toBeTruthy()
})

it('清除可选资料时发送 null，且个人资料写入不包含角色', async () => {
  const mock = createMockFetch('success')
  const writes: unknown[] = []
  openAccountPage(async (input, init) => {
    const url = new URL(input instanceof Request ? input.url : String(input), 'https://local.test')
    if (url.pathname === '/api/v1/accounts/me' && init?.method === 'GET')
      return response(init, { account: profile })
    if (url.pathname === '/api/v1/accounts/me' && init?.method === 'PATCH') {
      writes.push(JSON.parse(String(init.body)))
      return response(init, {
        account: { ...profile, email: undefined, institution_name: undefined, version: 2 },
      })
    }
    return mock(input, init)
  })

  const email = await screen.findByRole('textbox', { name: '邮箱' })
  const institution = screen.getByRole('textbox', { name: '自述单位' })
  fireEvent.change(email, { target: { value: '' } })
  fireEvent.change(institution, { target: { value: '' } })
  fireEvent.click(screen.getByRole('button', { name: '保存资料' }))

  await screen.findByRole('status')
  expect(writes).toEqual([{ expected_version: 1, email: null, institution_name: null }])
  expect(JSON.stringify(writes)).not.toContain('roles')
})

it('版本冲突保留输入，用户重新提交时使用服务端返回的新版本', async () => {
  const mock = createMockFetch('success')
  const writes: Array<Record<string, unknown>> = []
  openAccountPage(async (input, init) => {
    const url = new URL(input instanceof Request ? input.url : String(input), 'https://local.test')
    if (url.pathname === '/api/v1/accounts/me' && init?.method === 'GET')
      return response(init, {
        account: writes.length ? { ...profile, email: 'updated@example.org', version: 2 } : profile,
      })
    if (url.pathname === '/api/v1/accounts/me' && init?.method === 'PATCH') {
      const body = JSON.parse(String(init.body)) as Record<string, unknown>
      writes.push(body)
      if (writes.length === 1)
        return response(init, { code: 'CONFLICT', message: '资料已更新', current_version: 2 }, 409)
      return response(init, {
        account: { ...profile, display_name: body.display_name, version: 3 },
      })
    }
    return mock(input, init)
  })

  const displayName = await screen.findByRole('textbox', { name: '显示名' })
  fireEvent.change(displayName, { target: { value: '新显示名' } })
  fireEvent.click(screen.getByRole('button', { name: '保存资料' }))
  await screen.findByRole('alert')
  expect(screen.getByRole('textbox', { name: '邮箱' })).toHaveProperty(
    'value',
    'updated@example.org',
  )
  expect(displayName).toHaveProperty('value', '新显示名')

  fireEvent.click(screen.getByRole('button', { name: '保存资料' }))
  await waitFor(() => expect(writes).toHaveLength(2))
  expect(writes.map((body) => body.expected_version)).toEqual([1, 2])
  expect(writes[1]).not.toHaveProperty('email')
  expect(writes[1]?.display_name).toBe('新显示名')
})

it('改密遇到版本冲突时保留输入，手动重试使用最新版本', async () => {
  const mock = createMockFetch('success')
  const versions: number[] = []
  openAccountPage(async (input, init) => {
    const url = new URL(input instanceof Request ? input.url : String(input), 'https://local.test')
    if (url.pathname === '/api/v1/accounts/me' && init?.method === 'GET')
      return response(init, { account: profile })
    if (url.pathname === '/api/v1/accounts/me/password') {
      versions.push(JSON.parse(String(init?.body)).expected_version)
      if (versions.length === 1)
        return response(init, { code: 'CONFLICT', message: '账号已更新', current_version: 2 }, 409)
      return response(init, { account_id: profile.account_id, version: 3 })
    }
    return mock(input, init)
  })

  fireEvent.change(await screen.findByLabelText('原密码'), {
    target: { value: 'current-password' },
  })
  for (const label of ['新密码', '再次输入新密码']) {
    fireEvent.change(screen.getByLabelText(label), { target: { value: 'new-password-123' } })
  }
  const submit = screen.getByRole('button', { name: '更改密码并退出设备' })
  fireEvent.click(submit)
  await screen.findByRole('alert')
  expect(versions).toEqual([1])
  fireEvent.click(submit)
  await screen.findByRole('heading', { name: '登录 ScholarFlow' })
  expect(versions).toEqual([1, 2])
})

it('改密结果丢失时说明可能已生效，不自动重发', async () => {
  const mock = createMockFetch('success')
  let sends = 0
  openAccountPage(async (input, init) => {
    const url = new URL(input instanceof Request ? input.url : String(input), 'https://local.test')
    if (url.pathname === '/api/v1/accounts/me') return response(init, { account: profile })
    if (url.pathname.endsWith('/password')) {
      sends++
      throw new TypeError()
    }
    return mock(input, init)
  })
  fireEvent.change(await screen.findByLabelText('原密码'), {
    target: { value: 'old-password-123' },
  })
  for (const label of ['新密码', '再次输入新密码'])
    fireEvent.change(screen.getByLabelText(label), { target: { value: 'new-password-123' } })
  fireEvent.click(screen.getByRole('button', { name: '更改密码并退出设备' }))
  await screen.findByText(/密码可能已修改/)
  expect(sends).toBe(1)
})

it('资料发生同字段冲突，重新读取失败时禁止提交，核对后保留本次输入', async () => {
  const mock = createMockFetch('success')
  let reads = 0
  const writes: unknown[] = []
  openAccountPage(async (input, init) => {
    const url = new URL(input instanceof Request ? input.url : String(input), 'https://local.test')
    if (url.pathname !== '/api/v1/accounts/me') return mock(input, init)
    if (init?.method === 'GET') {
      reads++
      if (reads === 2) throw new TypeError()
      return response(init, {
        account: reads === 1 ? profile : { ...profile, display_name: '另一端的名称', version: 3 },
      })
    }
    writes.push(JSON.parse(String(init?.body)))
    if (writes.length === 1)
      return response(init, { code: 'CONFLICT', message: '资料有变化', current_version: 2 }, 409)
    return response(init, { account: { ...profile, display_name: '本次名称', version: 4 } })
  })
  const name = await screen.findByRole('textbox', { name: '显示名' })
  fireEvent.change(name, { target: { value: '本次名称' } })
  const save = screen.getByRole('button', { name: '保存资料' })
  fireEvent.click(save)
  const reload = await screen.findByText('重新读取资料')
  expect(save).toHaveProperty('disabled', true)
  expect(writes).toHaveLength(1)
  fireEvent.click(reload)
  await screen.findByText(/另一端的名称/)
  expect(name).toHaveProperty('value', '本次名称')
  fireEvent.click(save)
  await screen.findByText('个人资料已保存。')
  expect(writes[1]).toEqual({ expected_version: 3, display_name: '本次名称' })
})
