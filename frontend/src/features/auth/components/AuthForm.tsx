import { Fragment, useId, useLayoutEffect, useRef, useState, type SubmitEvent } from 'react'
import { ApiError } from '@/api/client'
import type { components } from '@/api/generated/schema'
import { Button, Input } from '@/components/ui'

type Credentials = components['schemas']['Credentials']
type AuthFormProps = {
  mode: 'login' | 'register'
  switching?: boolean
  onSubmit: (credentials: Credentials) => Promise<void>
}

type Field = 'login_name' | 'password' | 'confirm'
type Issue = { field?: Field; message: string; requestId?: string }

function validate(
  register: boolean,
  { login_name, password }: Credentials,
  confirm: string,
): Issue | undefined {
  if (!login_name) return { field: 'login_name', message: '请输入登录名。' }
  if (register && !/^[A-Za-z0-9_]{4,32}$/.test(login_name)) {
    return { field: 'login_name', message: '请使用 4 至 32 个英文字母、数字或下划线。' }
  }
  if (Array.from(login_name).length > 128) {
    return { field: 'login_name', message: '登录名最多 128 个字符。' }
  }
  if (!password) return { field: 'password', message: '请输入密码。' }
  const length = Array.from(password).length
  if (register && (length < 12 || length > 128)) {
    return { field: 'password', message: '密码长度应为 12 至 128 个字符。' }
  }
  if (length > 1024) return { field: 'password', message: '密码最多 1024 个字符。' }
  if (register && password !== confirm) {
    return { field: 'confirm', message: '两次输入的密码不一致，请重新确认。' }
  }
}

function PasswordInput({
  name,
  register,
  error,
}: {
  name: 'password' | 'confirm'
  register: boolean
  error: string
}) {
  const [visible, setVisible] = useState(false)
  const label = name === 'confirm' ? '确认密码' : '密码'
  return (
    <div className="relative">
      <Input
        autoComplete={register ? 'new-password' : 'current-password'}
        className="h-[42px] pr-11!"
        error={error}
        label={label}
        name={name}
        placeholder={
          name === 'confirm' ? '请再次输入密码' : register ? '12 至 128 个字符' : '请输入密码'
        }
        required
        type={visible ? 'text' : 'password'}
      />
      <button
        aria-label={(visible ? '隐藏' : '显示') + label}
        className="absolute right-1 top-8 flex size-[34px] items-center justify-center rounded text-muted hover:text-ink"
        onClick={() => setVisible(!visible)}
        type="button"
      >
        <svg
          aria-hidden="true"
          width="18"
          height="18"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.7"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <path d="M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12Z" />
          <circle cx="12" cy="12" r="3" />
          {visible && <path d="m3 3 18 18" />}
        </svg>
      </button>
    </div>
  )
}

export function AuthForm(props: AuthFormProps) {
  return <CredentialsForm key={props.mode} {...props} />
}

function CredentialsForm({ mode, switching, onSubmit }: AuthFormProps) {
  const register = mode === 'register'
  const hintId = useId()
  const formRef = useRef<HTMLFormElement>(null)
  const [issue, setIssue] = useState<Issue>()
  const [busy, setBusy] = useState(false)

  useLayoutEffect(() => {
    if (!issue?.field) return
    const input = formRef.current?.elements.namedItem(issue.field)
    if (input instanceof HTMLInputElement) input.focus()
  }, [issue])

  async function submit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault()
    if (busy || switching) return
    const fields = new FormData(event.currentTarget)
    const credentials: Credentials = {
      login_name: String(fields.get('login_name')).trim(),
      password: String(fields.get('password')),
      remember_me: fields.has('remember_me'),
    }
    const invalid = validate(register, credentials, String(fields.get('confirm')))
    setIssue(invalid)
    if (invalid) return
    setBusy(true)
    try {
      await onSubmit(credentials)
    } catch (error) {
      if (error instanceof ApiError) {
        setIssue(
          register && error.loginNameTaken
            ? { field: 'login_name', message: error.message }
            : { message: error.message, requestId: error.requestId },
        )
      } else {
        setIssue({ message: '暂时无法完成请求，请稍后重试。' })
      }
    } finally {
      setBusy(false)
    }
  }

  return (
    <form
      aria-label={register ? '注册' : '登录'}
      method="post"
      noValidate
      onSubmit={submit}
      ref={formRef}
    >
      <fieldset
        className="grid min-w-0 gap-4 [--ink:#111] [--line:#d4d4d8] [--radius-sm:6px]"
        disabled={busy || switching}
        onChange={() => setIssue(undefined)}
      >
        <Input
          autoCapitalize="none"
          autoComplete="username"
          className="h-[42px]"
          error={issue?.field === 'login_name' ? issue.message : ''}
          label="登录名"
          name="login_name"
          placeholder={register ? '4 至 32 个英文字母、数字或下划线' : '请输入登录名'}
          required
          spellCheck={false}
        />
        {/* 提交后只重置密码和可见状态，保留登录名与保持登录选择。 */}
        <Fragment key={busy ? 'pending' : 'editing'}>
          <PasswordInput
            name="password"
            register={register}
            error={issue?.field === 'password' ? issue.message : ''}
          />
          {register && (
            <PasswordInput
              name="confirm"
              register
              error={issue?.field === 'confirm' ? issue.message : ''}
            />
          )}
        </Fragment>
        <div>
          <label className="flex w-fit cursor-pointer items-center gap-2">
            <input
              aria-describedby={hintId}
              className="size-4 accent-[#1a56db]"
              name="remember_me"
              type="checkbox"
            />
            保持登录 30 天
          </label>
          <p className="mt-1.5 text-xs leading-5 text-muted" id={hintId}>
            科研人员默认登录 7 天，工作人员最多 2 小时。
            <br />
            使用公共设备时，请在离开前退出登录。
          </p>
        </div>
        {issue && !issue.field && (
          <div role="alert" className="text-sm text-danger">
            <p>{issue.message}</p>
            {issue.requestId && (
              <p className="mt-1 text-xs text-muted">请求编号 {issue.requestId}</p>
            )}
          </div>
        )}
        <Button className="h-11 bg-[#111]! hover:bg-[#27272a]!" loading={busy} type="submit">
          {register ? '注册' : '登录'}
        </Button>
      </fieldset>
    </form>
  )
}
