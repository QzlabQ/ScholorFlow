import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { ApiError } from '@/api/client'
import { AuthForm } from './AuthForm'

afterEach(cleanup)

function fill(label: string, value: string) {
  fireEvent.change(screen.getByLabelText(label), { target: { value } })
}

function submit(name: '注册' | '登录') {
  fireEvent.click(screen.getByRole('button', { name }))
}

it('注册只发送去除首尾空白的登录名、原密码和保持登录选择，等待时禁止重复提交', async () => {
  let complete: () => void
  const send = vi.fn(
    () =>
      new Promise<void>((resolve) => {
        complete = resolve
      }),
  )
  render(<AuthForm mode="register" onSubmit={send} />)
  const password = ' ' + crypto.randomUUID() + ' '
  fill('登录名', '  Test_01  ')
  fill('密码', password)
  fill('确认密码', password)
  const remember = screen.getByRole<HTMLInputElement>('checkbox', { name: '保持登录 30 天' })
  expect(remember.checked).toBe(false)
  fireEvent.click(remember)
  submit('注册')
  submit('注册')
  expect(send).toHaveBeenCalledExactlyOnceWith({
    login_name: 'Test_01',
    password,
    remember_me: true,
  })
  expect(screen.getByRole('button', { name: '注册' }).getAttribute('aria-busy')).toBe('true')
  await act(async () => complete())
  expect(screen.getByLabelText<HTMLInputElement>('密码').value).toBe('')
})

it.each([
  ['register', 'abc', 12, '登录名'],
  ['register', 'a'.repeat(33), 12, '登录名'],
  ['register', 'name@example.org', 12, '登录名'],
  ['register', 'user', 11, '密码'],
  ['register', 'user', 129, '密码'],
  ['login', '  ', 1, '登录名'],
  ['login', 'a'.repeat(129), 1, '登录名'],
  ['login', 'user', 0, '密码'],
  ['login', 'user', 1025, '密码'],
] as const)('%s 拒绝不合规的 %s 或长度为 %d 的密码', (mode, login, length, field) => {
  const send = vi.fn()
  render(<AuthForm mode={mode} onSubmit={send} />)
  fill('登录名', login)
  fill('密码', '字'.repeat(length))
  submit(mode === 'login' ? '登录' : '注册')
  const target = screen.getByLabelText(field)
  expect(target.getAttribute('aria-invalid')).toBe('true')
  expect(document.activeElement).toBe(target)
  expect(send).not.toHaveBeenCalled()
})

it('密码按 Unicode 字符计算长度，确认不一致时停在本页，重名时清除密码、保留其他选择', async () => {
  const message = '登录名已使用，请登录或更换登录名。'
  const send = vi
    .fn()
    .mockRejectedValue(
      new ApiError(409, 'CONFLICT', crypto.randomUUID(), message, undefined, [], null, true),
    )
  render(<AuthForm mode="register" onSubmit={send} />)
  const password = '🌿'.repeat(128)
  fill('登录名', 'Test_01')
  fill('密码', password)
  fireEvent.click(screen.getByRole('checkbox'))
  submit('注册')
  expect(document.activeElement).toBe(screen.getByLabelText('确认密码'))
  expect(send).not.toHaveBeenCalled()
  fill('确认密码', password)
  submit('注册')
  const error = await screen.findByText(message)
  const login = screen.getByLabelText<HTMLInputElement>('登录名')
  expect(login.getAttribute('aria-describedby')).toContain(error.id)
  expect(document.activeElement).toBe(login)
  expect(login.value).toBe('Test_01')
  expect(screen.getByRole<HTMLInputElement>('checkbox').checked).toBe(true)
  expect(screen.getByLabelText<HTMLInputElement>('密码').value).toBe('')
  expect(screen.getByLabelText<HTMLInputElement>('确认密码').value).toBe('')
})

it('切换期间禁止向旧表单提交，同一模式恢复时保留输入，进入注册后隔离两份表单', () => {
  const send = vi.fn()
  const { rerender } = render(<AuthForm mode="login" onSubmit={send} />)
  fill('登录名', 'reader77')
  fill('密码', crypto.randomUUID())
  rerender(<AuthForm mode="login" switching onSubmit={send} />)
  expect(screen.getByLabelText('登录名').matches(':disabled')).toBe(true)
  expect(screen.getByLabelText('密码').matches(':disabled')).toBe(true)
  fireEvent.submit(screen.getByRole('form', { name: '登录' }))
  expect(send).not.toHaveBeenCalled()
  rerender(<AuthForm mode="login" onSubmit={send} />)
  expect(screen.getByDisplayValue('reader77')).toBeTruthy()
  rerender(<AuthForm mode="register" onSubmit={send} />)
  expect(screen.getByRole('form', { name: '注册' })).toBeTruthy()
  expect(screen.getByLabelText<HTMLInputElement>('登录名').value).toBe('')
  expect(screen.getByLabelText<HTMLInputElement>('密码').value).toBe('')
})

it('注册回执冲突显示核实提示和请求编号，不将登录名标为错误', async () => {
  const id = crypto.randomUUID()
  const message = '请先检查当前会话。若已注册，请用原账号登录，避免重复提交。'
  const send = vi.fn().mockRejectedValue(new ApiError(409, 'CONFLICT', id, message))
  render(<AuthForm mode="register" onSubmit={send} />)
  const password = crypto.randomUUID()
  fill('登录名', 'Test_01')
  fill('密码', password)
  fill('确认密码', password)
  submit('注册')
  const error = await screen.findByRole('alert')
  expect(error.textContent).toContain(message)
  expect(error.textContent).toContain(id)
  expect(screen.getByLabelText('登录名').getAttribute('aria-invalid')).not.toBe('true')
})

it.each([
  [401, 'UNAUTHENTICATED', '登录名或密码错误。'],
  [429, 'RATE_LIMITED', '请求过于频繁，请在 65 秒后重试。'],
  [503, 'SERVICE_UNAVAILABLE', '服务暂不可用，请稍后重试。'],
] as const)(
  '登录收到 %d 后显示请求模块的提示和编号，并可重新输入密码',
  async (status, code, message) => {
    const requestId = crypto.randomUUID()
    const send = vi.fn().mockRejectedValue(new ApiError(status, code, requestId, message))
    render(<AuthForm mode="login" onSubmit={send} />)
    fill('登录名', 'user')
    fill('密码', crypto.randomUUID())
    submit('登录')
    const error = await screen.findByRole('alert')
    expect(error.textContent).toContain(message)
    expect(error.textContent).toContain(requestId)
    expect(screen.getByLabelText<HTMLInputElement>('密码').value).toBe('')
    expect(screen.getByRole<HTMLButtonElement>('button', { name: '登录' }).disabled).toBe(false)
  },
)

it('登录不套用注册长度限制，异常不显示原始信息，切换模式清除输入及错误', async () => {
  const send = vi.fn().mockRejectedValue(new Error('原始异常'))
  const { rerender } = render(<AuthForm mode="login" onSubmit={send} />)
  const password = crypto.randomUUID().slice(0, 8)
  fill('登录名', 'ab')
  fill('密码', password)
  fireEvent.click(screen.getByRole('button', { name: '显示密码' }))
  expect(screen.getByLabelText<HTMLInputElement>('密码').type).toBe('text')
  fireEvent.click(screen.getByRole('button', { name: '隐藏密码' }))
  submit('登录')
  expect((await screen.findByRole('alert')).textContent).toContain('请稍后重试')
  expect(screen.queryByText(/原始异常/)).toBeNull()
  expect(send).toHaveBeenCalledExactlyOnceWith({ login_name: 'ab', password, remember_me: false })
  rerender(<AuthForm mode="register" onSubmit={send} />)
  expect(screen.getByLabelText<HTMLInputElement>('登录名').value).toBe('')
  expect(screen.queryByRole('alert')).toBeNull()
})
