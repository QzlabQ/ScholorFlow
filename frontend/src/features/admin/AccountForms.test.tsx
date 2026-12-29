import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { CreateAccountForm, ResetPasswordForm } from './AccountForms'

afterEach(cleanup)

function fill(label: string, value: string) {
  fireEvent.change(screen.getByLabelText(label), { target: { value } })
}

it('新账号默认仅有科研人员角色，保留密码中的空格，省略空白资料和确认密码', () => {
  const submit = vi.fn()
  render(<CreateAccountForm busy={false} onCancel={vi.fn()} onSubmit={submit} />)
  const password = ' ' + crypto.randomUUID() + ' '
  fill('登录名', '  Reader_01  ')
  fill('显示名', '  ')
  fill('初始密码', password)
  fill('确认密码', password)
  fireEvent.click(screen.getByRole('button', { name: '创建账号' }))
  expect(submit).toHaveBeenCalledExactlyOnceWith({
    login_name: 'Reader_01',
    password,
    roles: ['researcher'],
  })
})

it('至少保留一个角色，可改为其他角色并填写选填资料', () => {
  const submit = vi.fn()
  render(<CreateAccountForm busy={false} onCancel={vi.fn()} onSubmit={submit} />)
  const researcher = screen.getByRole<HTMLInputElement>('checkbox', { name: '科研人员' })
  const reviewer = screen.getByRole<HTMLInputElement>('checkbox', { name: '审核人' })
  expect(researcher.disabled).toBe(true)
  fireEvent.click(reviewer)
  fireEvent.click(researcher)
  expect(reviewer.disabled).toBe(true)
  const password = crypto.randomUUID()
  fill('登录名', 'user01')
  fill('显示名', '  审核人员  ')
  fill('邮箱', 'reviewer@example.invalid')
  fill('单位', '  示例单位 ')
  fill('初始密码', password)
  fill('确认密码', password)
  fireEvent.click(screen.getByRole('button', { name: '创建账号' }))
  expect(submit).toHaveBeenCalledExactlyOnceWith({
    login_name: 'user01',
    display_name: '审核人员',
    email: 'reviewer@example.invalid',
    institution_name: '示例单位',
    password,
    roles: ['reviewer'],
  })
})

it.each([
  ['登录名', 'bad-name'],
  ['显示名', '字'.repeat(81)],
  ['邮箱', 'test@example'],
  ['单位', '字'.repeat(201)],
  ['初始密码', '字'.repeat(11)],
  ['初始密码', '字'.repeat(129)],
  ['确认密码', '不同的输入'],
])('创建账号时聚焦不符合要求的%s', (field, value) => {
  const submit = vi.fn()
  render(<CreateAccountForm busy={false} onCancel={vi.fn()} onSubmit={submit} />)
  const password = crypto.randomUUID()
  fill('登录名', 'user01')
  fill('初始密码', password)
  fill('确认密码', password)
  fill(field, value)
  fireEvent.click(screen.getByRole('button', { name: '创建账号' }))
  const input = screen.getByLabelText(field)
  expect(input.getAttribute('aria-invalid')).toBe('true')
  expect(document.activeElement).toBe(input)
  expect(submit).not.toHaveBeenCalled()
})

it('重置密码按 Unicode 字符计数，并要求两次输入完全一致', () => {
  const submit = vi.fn()
  render(<ResetPasswordForm busy={false} onCancel={vi.fn()} onSubmit={submit} />)
  const save = screen.getByRole('button', { name: '重置密码' })
  const short = '𠮷'.repeat(11)
  fill('新密码', short)
  fill('确认密码', short)
  fireEvent.click(save)
  expect(document.activeElement).toBe(screen.getByLabelText('新密码'))
  const password = short + '字'
  fill('新密码', password)
  fireEvent.click(save)
  expect(document.activeElement).toBe(screen.getByLabelText('确认密码'))
  expect(submit).not.toHaveBeenCalled()
  fill('确认密码', password)
  fireEvent.click(save)
  expect(submit).toHaveBeenCalledExactlyOnceWith(password)
})

it('确认期间锁定输入并阻止重复提交，取消时不发送密码', () => {
  const props = { onCancel: vi.fn(), onSubmit: vi.fn() }
  const { rerender } = render(<ResetPasswordForm {...props} busy={false} />)
  const password = crypto.randomUUID()
  fill('新密码', password)
  fill('确认密码', password)
  rerender(<ResetPasswordForm {...props} busy />)
  expect(screen.getByLabelText('新密码').matches(':disabled')).toBe(true)
  fireEvent.submit(screen.getByRole('form', { name: '重置密码' }))
  rerender(<ResetPasswordForm {...props} busy={false} />)
  fireEvent.click(screen.getByRole('button', { name: '取消' }))
  expect(props.onCancel).toHaveBeenCalledOnce()
  expect(props.onSubmit).not.toHaveBeenCalled()
})
