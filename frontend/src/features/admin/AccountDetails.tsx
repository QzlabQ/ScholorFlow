import { useState } from 'react'
import { Button, StatusBadge } from '@/components/ui'
import { ResetPasswordForm, RoleFields } from './AccountForms'
import { roleNames, type Action, type Profile, type Role } from './accounts'

type Mode = 'view' | 'roles' | 'reset'
type Props = {
  profile: Profile
  self: boolean
  busy: boolean
  mode: Mode
  changeMode: (mode: Mode) => void
  ask: (action: Action) => void
}

function EditRoles({ profile, busy, ask, changeMode }: Props) {
  const [roles, setRoles] = useState<Role[]>(profile.roles)
  const same =
    roles.length === profile.roles.length && roles.every((role) => profile.roles.includes(role))
  return (
    <div className="grid gap-4">
      <RoleFields roles={roles} onChange={setRoles} disabled={busy} />
      <div className="flex gap-2">
        <Button
          disabled={busy || same || !roles.length}
          onClick={() => ask({ kind: 'roles', profile, roles })}
        >
          保存角色
        </Button>
        <Button disabled={busy} variant="secondary" onClick={() => changeMode('view')}>
          取消
        </Button>
      </div>
    </div>
  )
}

export function AccountDetails(props: Props) {
  const { profile, self, busy, mode, changeMode, ask } = props
  const fields = [
    ['登录名', profile.login_name],
    ['当前角色', roleNames(profile.roles)],
    ['单位', profile.institution_name],
    ['邮箱', profile.email],
    ['账号编号', profile.account_id],
  ]
  return (
    <div className="grid gap-5">
      <div className="flex items-center gap-2">
        <h3 className="min-w-0 flex-1 font-bold text-ink wrap-anywhere">
          {profile.display_name}
          {self && '（本人）'}
        </h3>
        <StatusBadge
          label={profile.enabled ? '已启用' : '已停用'}
          tone={profile.enabled ? 'success' : 'danger'}
        />
        <span className="text-xs text-muted">第 {profile.version} 版</span>
      </div>
      <dl className="grid grid-cols-[5em_minmax(0,1fr)] gap-y-3 text-sm">
        {fields.map(([label, value]) => (
          <div key={label} className="contents">
            <dt className="text-muted">{label}</dt>
            <dd className="wrap-anywhere">{value || '未填写'}</dd>
          </div>
        ))}
      </dl>
      <div className="border-t border-line pt-4">
        {mode === 'roles' ? (
          <EditRoles {...props} />
        ) : mode === 'reset' ? (
          <ResetPasswordForm
            busy={busy}
            onCancel={() => changeMode('view')}
            onSubmit={(password) => ask({ kind: 'reset', profile, password })}
          />
        ) : (
          <div className="flex flex-wrap gap-2 text-sm">
            <Button onClick={() => changeMode('roles')} disabled={busy}>
              调整角色
            </Button>
            <Button variant="secondary" onClick={() => changeMode('reset')} disabled={busy}>
              重置密码
            </Button>
            <Button
              variant={profile.enabled ? 'danger' : 'secondary'}
              disabled={busy}
              aria-haspopup="dialog"
              onClick={(event) => {
                event.currentTarget.focus()
                ask({ kind: 'status', profile })
              }}
            >
              {profile.enabled ? '停用账号' : '启用账号'}
            </Button>
          </div>
        )}
      </div>
    </div>
  )
}
