import { useState, type SubmitEvent } from 'react'
import type { components } from '@/api/generated/schema'
import { Button, Input } from '@/components/ui'
import { roleLabels, type Role } from './accounts'

type NewAccount = components['schemas']['AdminCreateAccount']
type FormProps<T> = {
  busy: boolean
  onCancel: () => void
  onSubmit: (value: T) => void
}

type RoleFieldsProps = {
  roles: Role[]
  onChange: (roles: Role[]) => void
  disabled?: boolean
}

export function RoleFields({ roles, onChange, disabled }: RoleFieldsProps) {
  return (
    <fieldset disabled={disabled} className="grid grid-cols-2 gap-2">
      <legend className="mb-2 font-semibold text-ink">
        角色 <span className="text-xs font-normal text-muted">至少保留一项</span>
      </legend>
      {(Object.keys(roleLabels) as Role[]).map((role) => {
        const selected = roles.includes(role)
        return (
          <label key={role} className="flex items-center gap-2">
            <input
              checked={selected}
              className="size-4 accent-primary"
              disabled={selected && roles.length === 1}
              onChange={() =>
                onChange(selected ? roles.filter((item) => item !== role) : [...roles, role])
              }
              type="checkbox"
            />
            {roleLabels[role]}
          </label>
        )
      })}
    </fieldset>
  )
}

export function CreateAccountForm(props: FormProps<NewAccount>) {
  return <AccountForm mode="create" {...props} />
}

export function ResetPasswordForm(props: FormProps<string>) {
  return <AccountForm mode="reset" {...props} />
}

type AccountFormProps =
  ({ mode: 'create' } & FormProps<NewAccount>) | ({ mode: 'reset' } & FormProps<string>)

function AccountForm(props: AccountFormProps) {
  const create = props.mode === 'create'
  const action = create ? '创建账号' : '重置密码'
  const [roles, setRoles] = useState<Role[]>(['researcher'])
  const [issue, setIssue] = useState<{ field: string; message: string }>()

  function error(field: string) {
    return issue?.field === field ? issue.message : ''
  }

  function submit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault()
    if (props.busy) return
    const form = event.currentTarget
    const values = new FormData(form)
    const read = (name: string) => String(values.get(name) ?? '')
    function invalid(field: string, message: string) {
      setIssue({ field, message })
      const input = form.elements.namedItem(field)
      if (input instanceof HTMLInputElement) input.focus()
    }

    const login = read('login_name').trim()
    const display = read('display_name').trim()
    const email = read('email').trim()
    const institution = read('institution_name').trim()
    if (create) {
      if (!/^[A-Za-z0-9_]{4,32}$/.test(login))
        return invalid('login_name', '请使用 4 至 32 个英文字母、数字或下划线。')
      if (Array.from(display).length > 80 || display.includes('\0'))
        return invalid('display_name', '显示名最多 80 个字符，不能包含空字符。')
      if (
        email &&
        (Array.from(email).length > 254 ||
          email.includes('\0') ||
          !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email))
      )
        return invalid('email', '请填写有效邮箱，最多 254 个字符。')
      if (Array.from(institution).length > 200 || institution.includes('\0'))
        return invalid('institution_name', '单位最多 200 个字符，不能包含空字符。')
    }

    const password = read('password')
    const length = Array.from(password).length
    if (length < 12 || length > 128 || password.includes('\0'))
      return invalid('password', '密码长度须为 12 至 128 个字符，不能包含空字符。')
    if (password !== read('confirm'))
      return invalid('confirm', '两次输入的密码不一致，请重新确认。')
    if (props.mode === 'reset') return props.onSubmit(password)
    props.onSubmit({
      login_name: login,
      password,
      roles,
      ...(display && { display_name: display }),
      ...(email && { email }),
      ...(institution && { institution_name: institution }),
    })
  }

  return (
    <form aria-label={action} autoComplete="off" method="post" noValidate onSubmit={submit}>
      <fieldset
        className="grid min-w-0 gap-4"
        disabled={props.busy}
        onChange={() => setIssue(undefined)}
      >
        {create && (
          <>
            <Input
              autoCapitalize="none"
              autoComplete="off"
              error={error('login_name')}
              label="登录名"
              name="login_name"
              placeholder="4 至 32 个英文字母、数字或下划线"
              required
              spellCheck={false}
            />
            <Input
              label="显示名"
              name="display_name"
              error={error('display_name')}
              placeholder="选填，留空时使用登录名"
            />
            <Input
              label="邮箱"
              name="email"
              type="email"
              error={error('email')}
              placeholder="选填"
            />
            <Input
              label="单位"
              name="institution_name"
              error={error('institution_name')}
              placeholder="选填"
            />
            <RoleFields roles={roles} onChange={setRoles} />
          </>
        )}
        <Input
          autoComplete="new-password"
          error={error('password')}
          label={create ? '初始密码' : '新密码'}
          name="password"
          placeholder="12 至 128 个字符"
          required
          type="password"
        />
        <Input
          autoComplete="new-password"
          error={error('confirm')}
          label="确认密码"
          name="confirm"
          required
          type="password"
        />
        <div className="flex justify-end gap-3">
          <Button onClick={props.onCancel} variant="secondary">
            取消
          </Button>
          <Button type="submit">{action}</Button>
        </div>
      </fieldset>
    </form>
  )
}
