import { ApiError, type createApiClient } from '@/api/client'
import type { components } from '@/api/generated/schema'

type Schema = components['schemas']
export type Api = ReturnType<typeof createApiClient>
export type Profile = Schema['AccountProfile']
export type Role = Profile['roles'][number]

export const roleLabels = {
  researcher: '科研人员',
  reviewer: '审核人',
  collector: '采集人员',
  admin: '管理员',
} satisfies Record<Role, string>

export function roleNames(roles: Role[]) {
  return roles.map((role) => roleLabels[role]).join('、')
}

export type Action =
  | { kind: 'create'; input: Schema['AdminCreateAccount'] }
  | { kind: 'roles'; profile: Profile; roles: Role[] }
  | { kind: 'status'; profile: Profile }
  | { kind: 'reset'; profile: Profile; password: string }

export function prepareAction(api: Api, action: Action, operatorId: string) {
  if (action.kind === 'create') {
    const { input } = action
    const request = api.prepare('post', '/admin/accounts', { body: input })
    return {
      title: '创建账号',
      confirmLabel: '确认创建',
      description: `将创建账号「${input.login_name}」，授予${roleNames(input.roles)}角色。当前管理员会话保持不变。`,
      success: '账号已创建。',
      send: async () => (await request.send()).data.account.account_id,
    }
  }

  const { profile } = action
  const path = { account_id: profile.account_id }
  const expected_version = profile.version
  function checkTarget(id: string, requestId: string) {
    if (id !== profile.account_id) throw new ApiError(200, 'INVALID_RESPONSE', requestId)
    return id
  }
  const target = '「' + profile.login_name + '」'
  const devices =
    profile.account_id === operatorId
      ? '这是你当前使用的账号，所有设备（包括本机）都将退出登录。'
      : '该账号在所有设备上的登录都将失效，其他账号不受影响。'

  if (action.kind === 'reset') {
    const request = api.prepare('put', '/admin/accounts/{account_id}/password', {
      path,
      body: { new_password: action.password, expected_version },
    })
    return {
      title: '重置密码',
      confirmLabel: '确认重置',
      description: '请确认已人工核实' + target + '的身份。原密码将失效。' + devices,
      success: '密码已重置，原密码及所有旧会话已失效。',
      send: async () => {
        const result = await request.send()
        return checkTarget(result.data.account_id, result.requestId)
      },
    }
  }

  const change = action.kind === 'roles' ? { roles: action.roles } : { enabled: !profile.enabled }
  const request = api.prepare('patch', '/admin/accounts/{account_id}', {
    path,
    body: { ...change, expected_version },
  })
  const verb = profile.enabled ? '停用' : '启用'
  const roles = action.kind === 'roles'
  return {
    title: roles ? '调整角色' : verb + '账号',
    confirmLabel: roles ? '确认调整' : '确认' + verb,
    description:
      action.kind === 'roles'
        ? `将${target}的角色从${roleNames(profile.roles)}调整为${roleNames(action.roles)}。${devices}`
        : `将${verb}${target}。${profile.enabled ? devices : '各设备上的旧会话不会恢复，需重新登录。'}`,
    success: roles ? '角色已更新，账号需重新登录。' : '账号已' + verb + '。',
    send: async () => {
      const result = await request.send()
      return checkTarget(result.data.account.account_id, result.requestId)
    },
  }
}
