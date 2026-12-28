import { expect, it } from 'vitest'
import { portalAction, type Claim, type Portal } from './portal'

const id = crypto.randomUUID()
const applicationId = crypto.randomUUID()
const portal = { portal_id: id, claimed: false, version: 3 } as Portal
const claim = { application_id: applicationId, portal_id: id, state: 'reviewing' } as Claim

it('访客与本人待审申请显示不同入口，已结束申请可重新申请', () => {
  expect(portalAction(portal, undefined, false)).toMatchObject({
    status: '可认领',
    label: '申请认领',
  })
  expect(portalAction(portal, claim, false)).toMatchObject({
    status: '申请中',
    to: `/researcher/claims?application_id=${applicationId}`,
  })
  expect(portalAction(portal, { ...claim, state: 'rejected' }, false).status).toBe('可认领')
})

it('仅本人授权显示管理入口，其他人只能提出门户归属申诉', () => {
  const claimed = { ...portal, claimed: true }
  expect(portalAction(claimed, claim, true).label).toBe('管理门户')
  expect(portalAction(claimed, claim, false)).toMatchObject({
    status: '已认领',
    label: '门户归属申诉',
  })
})
