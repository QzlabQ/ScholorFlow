import { useEffect, useRef, useState, type FormEvent } from 'react'
import { useNavigate } from 'react-router'
import { ApiError } from '@/api/client'
import type { components } from '@/api/generated/schema'
import { Button, ErrorState, Input, LoadingState } from '@/components/ui'
import { ResearcherLayout } from '@/layouts/WorkspaceLayout'
import { useSession } from '../useSession'

type AccountProfile = components['schemas']['AccountProfile']
type EditProfile = components['schemas']['EditProfile']
type ChangePassword = components['schemas']['ChangePassword']
type Client = ReturnType<typeof useSession>['api']

function profileAttempt(api: Client, body: EditProfile) {
  const prepared = api.prepare('patch', '/accounts/me', { body })
  return () => prepared.send()
}

function passwordAttempt(api: Client, body: ChangePassword) {
  const prepared = api.prepare('put', '/accounts/me/password', { body })
  return () => prepared.send()
}

function requestError(error: unknown, fallback: string) {
  if (error instanceof ApiError) return `${error.message} 请求编号 ${error.requestId}`
  return fallback
}

export function AccountSettingsPage() {
  const { account, api, expire, verify } = useSession()
  const navigate = useNavigate()
  const [profile, setProfile] = useState<AccountProfile | null>(null)
  const [displayName, setDisplayName] = useState('')
  const [email, setEmail] = useState('')
  const [institutionName, setInstitutionName] = useState('')
  const [expectedVersion, setExpectedVersion] = useState(0)
  const [loading, setLoading] = useState(true)
  const [loadingError, setLoadingError] = useState('')
  const [loadAttempt, setLoadAttempt] = useState(0)
  const [saving, setSaving] = useState(false)
  const [profileError, setProfileError] = useState('')
  const [conflict, setConflict] = useState<'review' | 'unavailable'>()
  const [profileStatus, setProfileStatus] = useState('')
  const profileRequest = useRef<
    { signature: string; send: ReturnType<typeof profileAttempt> } | undefined
  >(undefined)
  const [currentPassword, setCurrentPassword] = useState('')
  const [newPassword, setNewPassword] = useState('')
  const [confirmPassword, setConfirmPassword] = useState('')
  const [passwordBusy, setPasswordBusy] = useState(false)
  const [passwordError, setPasswordError] = useState('')
  const [retryUntil, setRetryUntil] = useState(0)
  const [retrySeconds, setRetrySeconds] = useState(0)
  const passwordRequest = useRef<
    { signature: string; send: ReturnType<typeof passwordAttempt> } | undefined
  >(undefined)

  useEffect(() => {
    const controller = new AbortController()
    api
      .get('/accounts/me', { signal: controller.signal })
      .then(({ data }) => {
        if (controller.signal.aborted) return
        setProfile(data.account)
        setDisplayName(data.account.display_name)
        setEmail(data.account.email ?? '')
        setInstitutionName(data.account.institution_name ?? '')
        setExpectedVersion(data.account.version)
        setLoadingError('')
      })
      .catch((error: unknown) => {
        if (controller.signal.aborted) return
        setLoadingError(requestError(error, '暂时无法读取个人资料，请重试。'))
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false)
      })
    return () => controller.abort()
  }, [api, loadAttempt])

  useEffect(() => {
    if (!retryUntil) return
    let timer = 0
    const update = () => {
      const remaining = Math.max(0, Math.ceil((retryUntil - Date.now()) / 1000))
      setRetrySeconds(remaining)
      if (!remaining && timer) window.clearInterval(timer)
    }
    update()
    timer = window.setInterval(update, 250)
    return () => window.clearInterval(timer)
  }, [retryUntil])

  async function refreshProfile(previous: AccountProfile) {
    setSaving(true)
    try {
      const {
        data: { account: latest },
      } = await api.get('/accounts/me')
      if (latest.account_id !== previous.account_id) throw new Error('账号已变化')
      if (displayName === previous.display_name) setDisplayName(latest.display_name)
      if (email === (previous.email ?? '')) setEmail(latest.email ?? '')
      if (institutionName === (previous.institution_name ?? ''))
        setInstitutionName(latest.institution_name ?? '')
      setProfile(latest)
      setExpectedVersion(latest.version)
      setConflict('review')
      setProfileError('资料已变化，已保留本次输入。请核对最新资料后再次保存。')
    } catch (error) {
      setConflict('unavailable')
      setProfileError(requestError(error, '无法核对最新资料，已保留输入，请重新读取。'))
    } finally {
      setSaving(false)
    }
  }

  async function saveProfile(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!profile) return
    if (conflict === 'unavailable') return
    const body: EditProfile = { expected_version: expectedVersion }
    if (displayName !== profile.display_name) body.display_name = displayName.trim() || null
    if (email !== (profile.email ?? '')) body.email = email.trim() || null
    if (institutionName !== (profile.institution_name ?? ''))
      body.institution_name = institutionName.trim() || null
    if (Object.keys(body).length === 1) {
      setProfileError('资料没有变化。')
      setProfileStatus('')
      return
    }

    setSaving(true)
    setProfileError('')
    setProfileStatus('')
    const signature = JSON.stringify(body)
    if (!profileRequest.current || profileRequest.current.signature !== signature) {
      profileRequest.current = { signature, send: profileAttempt(api, body) }
    }
    try {
      const { data } = await profileRequest.current.send()
      profileRequest.current = undefined
      setProfile(data.account)
      setExpectedVersion(data.account.version)
      setDisplayName(data.account.display_name)
      setEmail(data.account.email ?? '')
      setInstitutionName(data.account.institution_name ?? '')
      setConflict(undefined)
      setProfileStatus('个人资料已保存。')
    } catch (error) {
      if (error instanceof ApiError && error.status === 409) {
        profileRequest.current = undefined
        await refreshProfile(profile)
      } else {
        if (!(error instanceof ApiError) || error.code !== 'NETWORK_ERROR')
          profileRequest.current = undefined
        setProfileError(requestError(error, '保存失败，请检查连接后重试。'))
      }
    } finally {
      setSaving(false)
    }
  }

  async function changePassword(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!profile) return
    if (newPassword !== confirmPassword) {
      setPasswordError('两次输入的新密码不一致。')
      return
    }
    if (newPassword === currentPassword) {
      setPasswordError('新密码不能与原密码相同。')
      return
    }

    setPasswordBusy(true)
    setPasswordError('')
    const body: ChangePassword = {
      current_password: currentPassword,
      new_password: newPassword,
      expected_version: profile.version,
    }
    const signature = JSON.stringify(body)
    if (!passwordRequest.current || passwordRequest.current.signature !== signature) {
      passwordRequest.current = { signature, send: passwordAttempt(api, body) }
    }
    try {
      await passwordRequest.current.send()
      passwordRequest.current = undefined
      setCurrentPassword('')
      setNewPassword('')
      setConfirmPassword('')
      expire()
      navigate('/login', { replace: true })
    } catch (error) {
      if (!(error instanceof ApiError) || error.code !== 'NETWORK_ERROR')
        passwordRequest.current = undefined
      if (error instanceof ApiError && error.status === 409 && error.currentVersion) {
        setProfile({ ...profile, version: error.currentVersion })
        setPasswordError(`${error.message} 已保留输入，请核对后重新提交。`)
        return
      }
      if (error instanceof ApiError && (error.status === 0 || error.status >= 500)) {
        setPasswordError('未收到确认，密码可能已修改。请先尝试用新密码登录，确认未生效后再重试。')
        return
      }
      if (error instanceof ApiError && error.status === 401) {
        try {
          if (await verify()) {
            setPasswordError(`原密码不正确。请求编号 ${error.requestId}`)
            setCurrentPassword('')
            passwordRequest.current = undefined
            return
          }
        } catch (verificationError) {
          setPasswordError(requestError(verificationError, '无法核实会话，请重试。'))
          return
        }
      }
      if (error instanceof ApiError && error.status === 429 && error.retryAfter !== null)
        setRetryUntil(Date.now() + error.retryAfter * 1000)
      setPasswordError(requestError(error, '修改密码失败，请检查连接后重试。'))
    } finally {
      setPasswordBusy(false)
    }
  }

  if (loading) return <LoadingState label="正在读取个人资料" />
  if (loadingError)
    return (
      <ResearcherLayout title="个人资料与账号安全">
        <ErrorState
          message={loadingError}
          onRetry={() => {
            setLoading(true)
            setLoadingError('')
            setLoadAttempt((attempt) => attempt + 1)
          }}
        />
      </ResearcherLayout>
    )
  if (!profile || !account) return null

  return (
    <ResearcherLayout title="个人资料与账号安全">
      <div className="grid max-w-3xl gap-6">
        <section className="rounded-(--radius) border border-line bg-surface p-6">
          <h2 className="text-lg font-bold text-ink">个人资料</h2>
          <p className="mt-1 text-sm text-muted">
            这些信息只用于账号设置，不会修改正式署名、学者资料或门户授权。
          </p>
          <form className="mt-5 grid gap-4" onSubmit={saveProfile}>
            <Input
              autoComplete="name"
              disabled={saving}
              label="显示名"
              maxLength={80}
              onChange={(event) => {
                setDisplayName(event.currentTarget.value)
                setProfileError('')
                setProfileStatus('')
              }}
              value={displayName}
              hint={`留空后保存会恢复为登录名 ${profile.login_name}。`}
            />
            <Input
              autoComplete="email"
              disabled={saving}
              label="邮箱"
              maxLength={254}
              onChange={(event) => {
                setEmail(event.currentTarget.value)
                setProfileError('')
                setProfileStatus('')
              }}
              type="email"
              value={email}
              hint="留空后保存会清除邮箱。"
            />
            <Input
              autoComplete="organization"
              disabled={saving}
              label="自述单位"
              maxLength={200}
              onChange={(event) => {
                setInstitutionName(event.currentTarget.value)
                setProfileError('')
                setProfileStatus('')
              }}
              value={institutionName}
              hint="留空后保存会清除自述单位。"
            />
            <div className="flex flex-wrap items-center gap-3">
              {conflict === 'review' && (
                <p className="w-full break-words text-sm text-muted">
                  最新资料（版本 {expectedVersion}） · 显示名 {profile.display_name} · 邮箱{' '}
                  {profile.email ?? '未填写'} · 单位 {profile.institution_name ?? '未填写'}
                </p>
              )}
              {conflict === 'unavailable' && (
                <Button
                  disabled={saving || passwordBusy}
                  onClick={() => void refreshProfile(profile)}
                >
                  重新读取资料
                </Button>
              )}
              <Button
                type="submit"
                loading={saving}
                disabled={saving || passwordBusy || conflict === 'unavailable'}
              >
                保存资料
              </Button>
              {profileStatus && (
                <p role="status" className="text-sm text-primary">
                  {profileStatus}
                </p>
              )}
            </div>
            {profileError && (
              <p role="alert" className="text-sm text-danger">
                {profileError}
              </p>
            )}
          </form>
          <dl className="mt-6 grid gap-2 border-t border-line pt-4 text-sm sm:grid-cols-2">
            <div>
              <dt className="text-muted">登录名</dt>
              <dd className="font-medium text-ink">{profile.login_name}</dd>
            </div>
            <div>
              <dt className="text-muted">账号角色</dt>
              <dd className="font-medium text-ink">{profile.roles.join('、')}</dd>
            </div>
          </dl>
        </section>

        <section
          id="password"
          className="scroll-mt-6 rounded-(--radius) border border-line bg-surface p-6"
        >
          <h2 className="text-lg font-bold text-ink">修改密码</h2>
          <p className="mt-1 text-sm text-muted">
            新密码长度为 12 至 128 个字符。修改成功后会退出所有设备，需要用新密码重新登录。
          </p>
          <form className="mt-5 grid gap-4" onSubmit={changePassword}>
            <Input
              autoComplete="current-password"
              disabled={passwordBusy}
              label="原密码"
              maxLength={1024}
              onChange={(event) => {
                setCurrentPassword(event.currentTarget.value)
                setPasswordError('')
              }}
              required
              type="password"
              value={currentPassword}
            />
            <Input
              autoComplete="new-password"
              disabled={passwordBusy}
              label="新密码"
              maxLength={128}
              minLength={12}
              onChange={(event) => {
                setNewPassword(event.currentTarget.value)
                setPasswordError('')
              }}
              required
              type="password"
              value={newPassword}
            />
            <Input
              autoComplete="new-password"
              disabled={passwordBusy}
              label="再次输入新密码"
              maxLength={128}
              minLength={12}
              onChange={(event) => {
                setConfirmPassword(event.currentTarget.value)
                setPasswordError('')
              }}
              required
              type="password"
              value={confirmPassword}
            />
            {retrySeconds > 0 && (
              <p role="status" className="text-sm text-warning">
                请等待 {retrySeconds} 秒后再试。
              </p>
            )}
            {passwordError && (
              <p role="alert" className="text-sm text-danger">
                {passwordError}
              </p>
            )}
            <div>
              <Button
                type="submit"
                loading={passwordBusy}
                disabled={saving || passwordBusy || retrySeconds > 0}
              >
                更改密码并退出设备
              </Button>
            </div>
          </form>
        </section>
      </div>
    </ResearcherLayout>
  )
}
