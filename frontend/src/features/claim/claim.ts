import type { components } from '@/api/generated/schema'

export type Claim = components['schemas']['ClaimSummary']
export type Detail = components['schemas']['ClaimDetail']
export type Evidence = components['schemas']['Evidence']

export const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i
export const orcid = /^\d{4}-\d{4}-\d{4}-\d{3}[\dX]$/
export const states: Record<Claim['state'], string> = {
  draft: '草稿',
  submitted: '已提交',
  verifying: '验证中',
  reviewing: '审核中',
  approved: '已通过',
  rejected: '已驳回',
  withdrawn: '已撤回',
}

export function validInstitutionUrl(value: string) {
  try {
    const url = new URL(value)
    return (
      ['http:', 'https:'].includes(url.protocol) &&
      !url.username &&
      !url.password &&
      value.length <= 2048
    )
  } catch {
    return false
  }
}

export function evidenceFrom(fields: {
  orcid: string
  institutionUrl: string
  doi: string
  attachments: string[]
}): Evidence {
  return {
    ...(fields.orcid.trim() ? { orcid: fields.orcid.trim() } : {}),
    ...(fields.institutionUrl.trim() ? { institution_url: fields.institutionUrl.trim() } : {}),
    ...(fields.doi.trim() ? { doi: fields.doi.trim() } : {}),
    ...(fields.attachments.length ? { attachment_ids: fields.attachments } : {}),
  }
}

export function editable(state: Claim['state']) {
  return state === 'draft' || state === 'rejected'
}
export function withdrawable(state: Claim['state']) {
  return ['draft', 'submitted', 'verifying', 'reviewing'].includes(state)
}
