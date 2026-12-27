import { ApiError, type createApiClient } from '@/api/client'
import type { components } from '@/api/generated/schema'

export type CorrectionApi = ReturnType<typeof createApiClient>
export type Submission = components['schemas']['SubmitCorrection']
export type Receipt = components['schemas']['CorrectionReceipt']
export type CorrectionState = Receipt['state']
export type Target = Pick<Submission, 'target_type' | 'target_id' | 'expected_version'>

export const targetNames = {
  achievement: '成果',
  scholar: '学者',
  institution: '机构',
  portal: '学者门户',
  contribution: '成果署名',
} satisfies Record<Submission['target_type'], string>

export const issueNames = {
  metadata: '著录信息',
  authorship: '作者署名',
  affiliation: '机构归属',
  privacy: '个人隐私',
  ownership: '门户归属申诉',
  other: '其他问题',
} satisfies Record<Submission['issue_type'], string>

export const stateNames = {
  submitted: '已提交',
  processing: '处理中',
  accepted: '已采纳',
  rejected: '已驳回',
} satisfies Record<CorrectionState, string>

export function errorText(error: unknown) {
  if (!(error instanceof ApiError)) return '暂时无法完成请求，请稍后重试。'
  return error.message.includes(error.requestId)
    ? error.message
    : error.message + ' 请求编号 ' + error.requestId
}

export const uuid = /^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i

export function validEvidence(value: string) {
  if (!/^https?:\/\/[^/?#]/.test(value) || /[\s\\]/.test(value) || Array.from(value).length > 2048)
    return false
  try {
    const url = new URL(value)
    return !url.username && !url.password
  } catch {
    return false
  }
}

// 详情页只传递公开对象定位信息。署名的版本取自所属成果。
export function correctionLink(
  target: Target & ({ view?: 'report' } | { view: 'appeal'; target_type: 'portal' }),
) {
  return (
    '/corrections?' +
    new URLSearchParams({
      ...(target.view === 'appeal' ? { view: 'appeal' } : {}),
      target_type: target.target_type,
      target_id: target.target_id,
      expected_version: String(target.expected_version),
    })
  )
}
