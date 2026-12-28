import type { components } from '@/api/generated/schema'

export type Portal = components['schemas']['Portal']
export type PortalWorks = components['schemas']['PortalWorks']
export type Claim = components['schemas']['ClaimSummary']
export type Work = components['schemas']['Work']
export type WorkType = Work['type']

export const tabs: { key: 'all' | WorkType; label: string }[] = [
  { key: 'all', label: '概览' },
  { key: 'paper', label: '论文' },
  { key: 'project', label: '项目' },
  { key: 'patent', label: '专利' },
  { key: 'award', label: '获奖' },
]

export const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i

export function portalAction(portal: Portal, claim: Claim | undefined, owner: boolean) {
  if (owner) return { status: '已认领', label: '管理门户', to: '/researcher' }
  if (portal.claimed)
    return {
      status: '已认领',
      label: '门户归属申诉',
      to: `/corrections?view=appeal&target_type=portal&target_id=${portal.portal_id}&expected_version=${portal.version}`,
    }
  if (claim && ['draft', 'submitted', 'verifying', 'reviewing'].includes(claim.state))
    return {
      status: '申请中',
      label: '查看申请进度',
      to: `/researcher/claims?application_id=${claim.application_id}`,
    }
  return {
    status: '可认领',
    label: '申请认领',
    to: `/researcher/claims?portal_id=${portal.portal_id}`,
  }
}
