import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { ApiError } from '@/api/client'
import type { createAppClient } from '@/app/api'
import { ClaimReviewPage } from './ClaimReviewPage'

const applicationId = '00000000-0000-4000-8000-000000000006'
const portalId = '00000000-0000-4000-8000-000000000003'
const applicantId = '00000000-0000-4000-8000-000000000011'
const reviewerId = '00000000-0000-4000-8000-000000000012'
const at = '2026-11-15T09:30:00+08:00'

function setup(
  options: { conflict?: boolean; hiddenAfterConflict?: boolean; attachments?: string[] } = {},
) {
  const claim = {
    application_id: applicationId,
    portal_id: portalId,
    applicant_id: applicantId,
    scholar_name: '林晓宁',
    state: 'reviewing' as const,
    version: 4,
    material_version: 1,
    updated_at: at,
    submitted_at: at,
  }
  let current = claim.state as string
  const prepare = vi.fn((_method, _path, request) => ({
    send: vi.fn(async () => {
      if (options.conflict) {
        current = 'withdrawn'
        throw new ApiError(409, 'CONFLICT', crypto.randomUUID())
      }
      current = request.body.decision
      return { data: { application_id: applicationId, state: current } }
    }),
  }))
  const api = {
    get: vi.fn(async (path) => {
      if (path === '/claims')
        return {
          data: {
            items: current === 'withdrawn' ? [] : [claim],
            total: current === 'withdrawn' ? 0 : 1,
          },
        }
      if (path === '/claims/{application_id}') {
        if (current === 'withdrawn' && options.hiddenAfterConflict)
          throw new ApiError(404, 'NOT_FOUND', crypto.randomUUID())
        return {
          data: {
            claim: { ...claim, state: current },
            statement: '申请本人门户',
            evidence: { orcid: '0000-0002-1825-0097', attachment_ids: options.attachments ?? [] },
            history: [{ state: current, at }],
          },
        }
      }
      return { data: new Blob(['proof']) }
    }),
    prepare,
  } as unknown as ReturnType<typeof createAppClient>
  render(
    <ClaimReviewPage
      api={api}
      account={{ account_id: reviewerId, login_name: 'reviewer', roles: ['reviewer'] }}
      verify={async () => true}
    />,
  )
  return { api, prepare }
}

afterEach(() => cleanup())

it('T-15 核验证据并二次确认后按打开时的版本批准', async () => {
  const { prepare } = setup()
  fireEvent.click(await screen.findByText(applicationId))
  await screen.findByText('申请本人门户')
  fireEvent.click(screen.getByRole('button', { name: '批准' }))
  expect(screen.getByRole('alert').textContent).toContain('请先核验证据')
  fireEvent.click(screen.getByRole('checkbox', { name: '已核验证据' }))
  fireEvent.click(screen.getByRole('button', { name: '批准' }))
  expect(screen.getByRole('dialog').textContent).toContain(portalId)
  fireEvent.click(screen.getByRole('button', { name: '确认提交' }))
  await waitFor(() =>
    expect(prepare).toHaveBeenCalledWith(
      'post',
      '/claims/{application_id}/decisions',
      expect.objectContaining({
        body: expect.objectContaining({
          expected_version: 4,
          decision: 'approved',
          evidence_checked: true,
        }),
      }),
    ),
  )
  expect(await screen.findByText('状态 approved')).toBeTruthy()
})

it('T-22 另一方先撤回时读取已生效状态且不重复提交', async () => {
  const { prepare } = setup({ conflict: true })
  fireEvent.click(await screen.findByText(applicationId))
  await screen.findByText('申请本人门户')
  fireEvent.click(screen.getByRole('checkbox', { name: '已核验证据' }))
  fireEvent.click(screen.getByRole('button', { name: '批准' }))
  fireEvent.click(screen.getByRole('button', { name: '确认提交' }))
  expect(await screen.findByText('状态 withdrawn')).toBeTruthy()
  expect(prepare).toHaveBeenCalledTimes(1)
  expect(screen.queryByRole('button', { name: '批准' })).toBeNull()
})

it('T-22 撤回后详情不可见时清除旧材料并刷新队列', async () => {
  const { prepare } = setup({ conflict: true, hiddenAfterConflict: true })
  fireEvent.click(await screen.findByText(applicationId))
  await screen.findByText('申请本人门户')
  fireEvent.click(screen.getByRole('checkbox', { name: '已核验证据' }))
  fireEvent.click(screen.getByRole('button', { name: '批准' }))
  fireEvent.click(screen.getByRole('button', { name: '确认提交' }))
  await screen.findByText('申请已移出当前可见范围，请核对队列。')
  expect(screen.queryByText('申请本人门户')).toBeNull()
  expect(screen.queryByRole('button', { name: '批准' })).toBeNull()
  await screen.findByText('共 0 项')
  expect(prepare).toHaveBeenCalledTimes(1)
})

it('未读取证明时不能批准，驳回理由不足也不能提交', async () => {
  const { prepare } = setup({ attachments: ['00000000-0000-4000-8000-000000000014'] })
  fireEvent.click(await screen.findByText(applicationId))
  await screen.findByText('申请本人门户')
  fireEvent.click(screen.getByRole('checkbox', { name: '已核验证据' }))
  fireEvent.click(screen.getByRole('button', { name: '批准' }))
  expect(screen.getByRole('alert').textContent).toContain('全部证明')
  fireEvent.click(screen.getByRole('button', { name: '驳回' }))
  expect(screen.getByRole('alert').textContent).toContain('10 个字符')
  expect(prepare).not.toHaveBeenCalled()
})

it('T-19 驳回时提交已核验证据与具体理由', async () => {
  const { prepare } = setup()
  fireEvent.click(await screen.findByText(applicationId))
  await screen.findByText('申请本人门户')
  fireEvent.click(screen.getByRole('checkbox', { name: '已核验证据' }))
  fireEvent.change(screen.getByRole('textbox', { name: '驳回理由' }), {
    target: { value: '  机构主页无法核实当前申请人的身份  ' },
  })
  fireEvent.click(screen.getByRole('button', { name: '驳回' }))
  expect(screen.getByRole('dialog').textContent).toContain('机构主页无法核实')
  fireEvent.click(screen.getByRole('button', { name: '确认提交' }))
  await waitFor(() =>
    expect(prepare).toHaveBeenCalledWith(
      'post',
      '/claims/{application_id}/decisions',
      expect.objectContaining({
        body: expect.objectContaining({
          decision: 'rejected',
          reason: '机构主页无法核实当前申请人的身份',
        }),
      }),
    ),
  )
  expect(await screen.findByText('状态 rejected')).toBeTruthy()
})

it('T-22 发送未完成时不能切换申请或筛选，失败后仅能重试原申请', async () => {
  const anotherId = '00000000-0000-4000-8000-000000000007'
  let rejectSend!: (error: ApiError) => void
  const send = vi.fn(
    () =>
      new Promise<never>((_resolve, reject) => {
        rejectSend = reject
      }),
  )
  const prepare = vi.fn(() => ({ send }))
  const claim = (id: string) => ({
    application_id: id,
    portal_id: portalId,
    applicant_id: applicantId,
    scholar_name: id === applicationId ? '林晓宁' : '陈晓宁',
    state: 'reviewing' as const,
    version: 4,
    material_version: 1,
    updated_at: at,
    submitted_at: at,
  })
  const api = {
    get: vi.fn(async (path, request) =>
      path === '/claims'
        ? { data: { items: [claim(applicationId), claim(anotherId)], total: 2 } }
        : {
            data: {
              claim: claim(request.path.application_id),
              statement: '申请本人门户',
              evidence: { attachment_ids: [] },
              history: [],
            },
          },
    ),
    prepare,
  } as unknown as ReturnType<typeof createAppClient>
  render(
    <ClaimReviewPage
      api={api}
      account={{ account_id: reviewerId, login_name: 'reviewer', roles: ['reviewer'] }}
      verify={async () => true}
    />,
  )
  fireEvent.click(await screen.findByText(applicationId))
  await screen.findByText('申请本人门户')
  fireEvent.click(screen.getByRole('checkbox', { name: '已核验证据' }))
  fireEvent.click(screen.getByRole('button', { name: '批准' }))
  fireEvent.click(screen.getByRole('button', { name: '确认提交' }))
  await waitFor(() => expect(send).toHaveBeenCalledTimes(1))
  expect(screen.getByRole('button', { name: /陈晓宁/ }).hasAttribute('disabled')).toBe(true)
  expect(screen.getByRole('combobox', { name: '办理状态' }).hasAttribute('disabled')).toBe(true)
  fireEvent.click(screen.getByRole('button', { name: /陈晓宁/ }))
  expect(screen.getByText(`申请编号 ${applicationId} · 版本 4`)).toBeTruthy()
  rejectSend(new ApiError(0, 'NETWORK_ERROR', crypto.randomUUID()))
  await screen.findByRole('button', { name: '读取最新办理结果' })
  fireEvent.click(screen.getByRole('button', { name: /陈晓宁/ }))
  await screen.findByText(`申请编号 ${anotherId} · 版本 4`)
  expect(screen.queryByRole('button', { name: '沿用原请求重试' })).toBeNull()
  expect(prepare).toHaveBeenCalledTimes(1)
})
