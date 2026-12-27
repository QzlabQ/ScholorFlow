import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, it, vi } from 'vitest'
import { createMockFetch } from '@/api/mock'
import { correctionLink } from '@/features/notification'
import { AppRoutes } from './AppRoutes'

const target = {
  target_type: 'achievement',
  target_id: crypto.randomUUID(),
  expected_version: 7,
} as const
const receiptNo = crypto.randomUUID()
const evidence = 'https://example.org/paper'
const reason = '请核对出版年份。'
const guest = createMockFetch('expired')
const member = createMockFetch('success')

afterEach(() => {
  cleanup()
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
})

function reply(init: RequestInit | undefined, data: object, status = 200, extra = {}) {
  const id = new Headers(init?.headers).get('X-Request-Id')!
  return Response.json(
    { request_id: id, schema_version: '1.0', ...data },
    {
      status,
      headers: {
        'X-Request-Id': id,
        'X-Schema-Version': '1.0',
        'Cache-Control': 'no-store',
        ...extra,
      },
    },
  )
}

function accepted(init?: RequestInit, token = crypto.randomUUID(), location = receiptNo) {
  return reply(init, { receipt_no: receiptNo, state: 'submitted' }, 201, {
    Location: '/api/v1/receipts/' + location,
    'Receipt-Token': token,
  })
}

function open(
  path = correctionLink(target),
  identity = guest,
  handle: typeof fetch = async (_, init) => accepted(init),
) {
  const requests = vi.fn(handle)
  vi.stubEnv('VITE_API_MOCK', undefined)
  vi.stubGlobal('fetch', (url: string, init?: RequestInit) =>
    url.startsWith('/api/v1/sessions/') ? identity(url, init) : requests(url, init),
  )
  render(
    <MemoryRouter initialEntries={[path]}>
      <AppRoutes />
    </MemoryRouter>,
  )
  return requests
}

const input = (label: string) => screen.getByLabelText<HTMLInputElement>(label, { exact: true })
const fill = (label: string, value: string) => fireEvent.change(input(label), { target: { value } })
const click = (name: string) => fireEvent.click(screen.getByRole('button', { name }))
async function fillReport() {
  await screen.findByLabelText('问题说明')
  fill('问题说明', reason)
  fill('证据网址', evidence)
}

it('访客从成果详情带入目标版本，重复点击只提交一次，凭据默认隐藏且可以手动保存', async () => {
  const token = crypto.randomUUID()
  const requests = open(undefined, guest, async (_, init) => accepted(init, token))
  await fillReport()
  fireEvent.click(screen.getByLabelText('作者署名'))
  click('提交纠错')
  click('提交纠错')
  await screen.findByText('申请已提交')
  expect(requests).toHaveBeenCalledOnce()
  const [url, init] = requests.mock.calls[0]!
  expect(url).toBe('/api/v1/corrections')
  expect(init?.method).toBe('POST')
  expect(JSON.parse(String(init?.body))).toEqual({
    ...target,
    issue_type: 'authorship',
    reason,
    evidence_url: evidence,
  })
  const headers = new Headers(init?.headers)
  expect(headers.has('X-CSRF-Token')).toBe(true)
  expect(headers.has('Idempotency-Key')).toBe(true)
  expect(input('私密凭据').type).toBe('password')
  click('显示凭据')
  expect(input('私密凭据').value === token).toBe(true)
  fireEvent.blur(window)
  expect(input('私密凭据').type).toBe('password')
  click('显示凭据')
  click('隐藏凭据')
  expect(input('私密凭据').type).toBe('password')
  click('继续提交')
  expect(input('问题说明').value).toBe('')
  expect(screen.queryByLabelText('私密凭据')).toBeNull()
})

it('署名纠错沿用所属成果版本，切换对象类型时清空旧编号和版本', async () => {
  const requests = open(correctionLink({ ...target, target_type: 'contribution' }))
  await fillReport()
  expect(input('当前版本').value).toBe('7')
  expect(screen.getByText(/版本号使用所属成果/)).toBeTruthy()
  fireEvent.change(screen.getByRole('combobox'), { target: { value: 'scholar' } })
  expect(input('对象编号').value).toBe('')
  expect(input('当前版本').value).toBe('')
  click('提交纠错')
  expect(document.activeElement).toBe(input('对象编号'))
  expect(requests).not.toHaveBeenCalled()
})

it.each([
  ['当前版本', '0'],
  ['当前版本', '1e3'],
  ['当前版本', '9007199254740992'],
  ['问题说明', '   '],
  ['问题说明', '字'.repeat(2001)],
  ['证据网址', 'javascript:alert(1)'],
  ['证据网址', 'https://person@example.org/x'],
  ['证据网址', 'https://example.org/' + 'a'.repeat(2048)],
])('拒绝无效的%s，定位输入项且不提交', async (field, value) => {
  const requests = open()
  await fillReport()
  fill(field, value)
  click('提交纠错')
  expect(input(field).getAttribute('aria-invalid')).toBe('true')
  expect(document.activeElement).toBe(input(field))
  expect(requests).not.toHaveBeenCalled()
})

it('T-19 版本冲突后保留输入，核对版本并修改再提交时换请求键', async () => {
  const requests = open(undefined, guest, async (_, init) =>
    reply(init, { code: 'CONFLICT', message: '版本变化', current_version: 8 }, 409),
  )
  await fillReport()
  click('提交纠错')
  expect((await screen.findByRole('alert')).textContent).toContain('第 8 版')
  expect(input('问题说明').value).toBe(reason)
  expect(input('当前版本').value).toBe('7')
  requests.mockImplementationOnce(async (_, init) => accepted(init))
  fill('当前版本', '8')
  click('提交纠错')
  await screen.findByText('申请已提交')
  const keys = requests.mock.calls.map(([, init]) =>
    new Headers(init?.headers).get('Idempotency-Key'),
  )
  expect(keys[0] !== keys[1]).toBe(true)
})

it('T-30 响应丢失后只手动重试，重用原内容和请求键', async () => {
  const identify = vi.fn(guest)
  const requests = open(undefined, identify)
  requests.mockRejectedValueOnce(new TypeError('offline'))
  await fillReport()
  expect(identify).toHaveBeenCalledOnce()
  click('提交纠错')
  await screen.findByRole('alert')
  expect(requests).toHaveBeenCalledOnce()
  fireEvent.focus(window)
  await waitFor(() => expect(identify).toHaveBeenCalledTimes(4))
  await screen.findByRole('button', { name: '提交纠错' })
  click('提交纠错')
  await screen.findByText('申请已提交')
  const [first, second] = requests.mock.calls.map(([, init]) => new Headers(init?.headers))
  expect(first?.get('Idempotency-Key') === second?.get('Idempotency-Key')).toBe(true)
  expect(first?.get('X-Request-Id') !== second?.get('X-Request-Id')).toBe(true)
})

it.each([
  [409, 'CONFLICT'],
  [429, 'RATE_LIMITED'],
  [403, 'FORBIDDEN'],
] as const)('T-30 响应丢失后重试遇到 %i，仍可用原请求键取回回执', async (status, code) => {
  const requests = open()
  requests.mockRejectedValueOnce(new TypeError('offline'))
  requests.mockImplementationOnce(async (_, init) =>
    reply(
      init,
      { code, message: '内部错误原文' },
      status,
      status === 429 ? { 'Retry-After': '1' } : {},
    ),
  )
  await fillReport()
  click('提交纠错')
  await screen.findByRole('alert')
  click('提交纠错')
  const error = await screen.findByRole('alert')
  if (status === 409) expect(error.textContent).toContain('用原内容重试')
  expect(error.textContent).not.toContain('内部错误原文')
  click('提交纠错')
  await screen.findByText('申请已提交')
  expect(requests).toHaveBeenCalledTimes(3)
  const keys = requests.mock.calls.map(([, init]) =>
    new Headers(init?.headers).get('Idempotency-Key'),
  )
  expect(new Set(keys).size).toBe(1)
})

it('回执地址与编号不符时不展示凭据，也不重复发出已受理的写入', async () => {
  const requests = open(undefined, guest, async (_, init) =>
    accepted(init, crypto.randomUUID(), crypto.randomUUID()),
  )
  await fillReport()
  click('提交纠错')
  await screen.findByText(/回执信息不一致/)
  click('提交纠错')
  await screen.findByText(/回执信息不一致/)
  expect(requests).toHaveBeenCalledOnce()
  expect(screen.queryByLabelText('私密凭据')).toBeNull()
})

it.each(['appeal', 'mine'])('访客进入 %s 时提示登录，不向私人接口发送请求', async (view) => {
  const requests = open('/corrections?view=' + view)
  expect(await screen.findByRole('heading', { level: 2, name: /登录/ })).toBeTruthy()
  expect(screen.queryByLabelText('问题说明')).toBeNull()
  expect(requests).not.toHaveBeenCalled()
})

it('登录后可对有争议的门户申诉，不提交账号或角色', async () => {
  const portal = { ...target, target_type: 'portal' } as const
  const requests = open(correctionLink({ ...portal, view: 'appeal' }), member)
  await fillReport()
  click('提交申诉')
  await screen.findByText('申请已提交')
  expect(JSON.parse(String(requests.mock.calls[0]?.[1]?.body))).toEqual({
    ...portal,
    issue_type: 'ownership',
    reason,
    evidence_url: evidence,
  })
  expect(screen.getByRole('link', { name: '查看我的申请' })).toBeTruthy()
})

it('T-30 未触发回焦时也要先核实身份，账号变化后不发出之前的回执凭据', async () => {
  const identify = vi.fn(guest).mockImplementationOnce(member)
  const requests = open('/corrections?view=receipt', identify)
  await screen.findByText(/当前账号/)
  fill('回执号', receiptNo)
  fill('私密凭据', crypto.randomUUID())
  click('查询进度')
  await screen.findByText('访客')
  expect(input('回执号').value).toBe('')
  expect(input('私密凭据').value.length).toBe(0)
  expect(requests).not.toHaveBeenCalled()
})

it('登录中途失效时清除本人页面，不循环读取受限记录', async () => {
  const requests = open('/corrections?view=mine', member, async (_, init) =>
    reply(init, { code: 'UNAUTHENTICATED', message: '已过期' }, 401, {
      'WWW-Authenticate': 'Session realm="ScholarFlow"',
    }),
  )
  expect(await screen.findByText('登录已过期')).toBeTruthy()
  expect(await screen.findByText('请登录后查看本人申请')).toBeTruthy()
  expect(screen.queryByText(/当前账号/)).toBeNull()
  expect(requests).toHaveBeenCalledOnce()
})

it('服务端仍返回已到期的会话时不切换为匿名提交', async () => {
  const requests = open(undefined, async (_, init) =>
    reply(init, {
      account: { account_id: crypto.randomUUID(), login_name: 'reader_a', roles: ['researcher'] },
      expires_at: new Date(Date.now() - 60000).toISOString(),
    }),
  )
  expect((await screen.findByRole('alert')).textContent).toContain('会话已到期')
  expect(screen.queryByText('访客')).toBeNull()
  expect(requests).not.toHaveBeenCalled()
})

it('T-30 切到我的申请前会话已退出时，不读取原账号列表', async () => {
  const identify = vi.fn(guest).mockImplementationOnce(member)
  const requests = open(undefined, identify)
  await screen.findByText(/当前账号/)
  fireEvent.click(screen.getByRole('link', { name: '我的申请' }))
  await screen.findByText('请登录后查看本人申请')
  expect(requests).not.toHaveBeenCalled()
})

it('T-30 回执和凭据不匹配时不区分哪项有误', async () => {
  open('/corrections?view=receipt', guest, async (_, init) =>
    reply(init, { code: 'NOT_FOUND', message: '内部错误原文' }, 404),
  )
  await screen.findByLabelText('回执号')
  fill('回执号', receiptNo)
  fill('私密凭据', crypto.randomUUID())
  click('查询进度')
  const error = await screen.findByRole('alert')
  expect(error.textContent).toContain('核对回执号和私密凭据')
  expect(error.textContent).not.toContain('内部错误原文')
})

it('访客从门户切到申诉，确认登录后保留原门户编号和版本', async () => {
  const identify = vi.fn(guest)
  open(correctionLink({ ...target, target_type: 'portal' }), identify)
  await screen.findByLabelText('问题说明')
  fireEvent.click(screen.getByRole('link', { name: '门户归属申诉' }))
  click('已登录，重新核实身份')
  await screen.findByText(/尚未检测到登录账号/)
  identify.mockImplementationOnce(member)
  click('已登录，重新核实身份')
  await screen.findByRole('button', { name: '提交申诉' })
  expect(input('对象编号').value).toBe(target.target_id)
  expect(input('当前版本').value).toBe('7')
})

it('T-30 匿名回执要求成对输入，只向对应编号发送请求头，编号不匹配不显示结果', async () => {
  const token = crypto.randomUUID()
  const requests = open('/corrections?view=receipt', guest, async (_, init) =>
    reply(init, { receipt_no: crypto.randomUUID(), state: 'accepted' }),
  )
  await screen.findByLabelText('回执号')
  click('查询进度')
  expect(screen.getByRole('alert').textContent).toContain('回执号')
  fill('回执号', receiptNo)
  click('查询进度')
  expect(screen.getByRole('alert').textContent).toContain('私密凭据')
  expect(requests).not.toHaveBeenCalled()
  fill('私密凭据', token)
  click('查询进度')
  await screen.findByText(/响应格式异常/)
  expect(screen.queryByText('已采纳')).toBeNull()
  requests.mockImplementationOnce(async (_, init) =>
    reply(init, { receipt_no: receiptNo, state: 'processing' }),
  )
  click('查询进度')
  await screen.findByText('处理中')
  expect(
    requests.mock.calls.every(
      ([url, init]) =>
        url === '/api/v1/receipts/' + receiptNo &&
        new Headers(init?.headers).get('Receipt-Token') === token,
    ),
  ).toBe(true)
  click('清空')
  expect(screen.queryByText('处理中')).toBeNull()
  expect(input('私密凭据').value.length).toBe(0)
})

it('提交前核验失败不发送内容，核实为原账号后可以继续提交', async () => {
  const identify = vi.fn(member)
  const requests = open(undefined, identify)
  await fillReport()
  identify.mockImplementationOnce(createMockFetch('unavailable'))
  click('提交纠错')
  expect((await screen.findByRole('alert')).textContent).toContain('请求编号')
  expect(screen.queryByRole('button', { name: '提交纠错' })).toBeNull()
  expect(requests).not.toHaveBeenCalled()
  click('重试')
  await screen.findByRole('button', { name: '提交纠错' })
  expect(input('问题说明').value).toBe(reason)
  click('提交纠错')
  await screen.findByText('申请已提交')
  expect(requests).toHaveBeenCalledOnce()
})

it('暂时不能核实身份时隐藏已填写的内容，同一会话重试后恢复，退出则丢弃', async () => {
  const identify = vi.fn(member)
  open(undefined, identify)
  await fillReport()
  identify.mockImplementationOnce(createMockFetch('unavailable'))
  fireEvent.focus(window)
  await screen.findByRole('alert')
  expect(screen.queryByRole('button', { name: '提交纠错' })).toBeNull()
  click('重试')
  await screen.findByRole('button', { name: '提交纠错' })
  expect(input('问题说明').value).toBe(reason)
  identify.mockImplementationOnce(guest)
  fireEvent.focus(window)
  await waitFor(() => expect(input('问题说明').value).toBe(''))
})
