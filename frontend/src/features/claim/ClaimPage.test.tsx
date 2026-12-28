import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, it, vi } from 'vitest'
import { ApiError } from '@/api/client'
import type { createAppClient } from '@/app/api'
import { ClaimPage } from './ClaimPage'
import type { Claim, Detail } from './claim'

const accountId = '00000000-0000-4000-8000-000000000011'
const portalId = '00000000-0000-4000-8000-000000000003'
const applicationId = '00000000-0000-4000-8000-000000000006'
const account = { account_id: accountId, login_name: 'applicant', roles: ['researcher' as const] }
const at = '2026-11-15T09:30:00+08:00'

function setup(state: Claim['state'] = 'draft', existing = true) {
  const currentAccount = {
    ...account,
    account_id: crypto.randomUUID(),
    roles: ['researcher' as const],
  }
  let exists = existing
  let claim: Claim = {
    application_id: applicationId,
    portal_id: portalId,
    applicant_id: currentAccount.account_id,
    scholar_name: '李青',
    state,
    version: state === 'rejected' ? 4 : 1,
    material_version: 1,
    updated_at: at,
    ...(state === 'rejected' ? { submitted_at: at } : {}),
  }
  let detail: Detail = {
    request_id: crypto.randomUUID(),
    schema_version: '1.0',
    claim,
    draft_version: 0,
    statement: state === 'rejected' ? '原申请说明' : '',
    evidence: {},
    history: [
      { state: 'draft', at },
      ...(state === 'rejected' ? [{ state: 'rejected' as const, at }] : []),
    ],
    ...(state === 'rejected' ? { decision_reason: '请补充机构主页。' } : {}),
  }
  let conflict = false
  let failSave = false
  const get = vi.fn(async (path: string) => {
    if (path === '/claims') return { data: { items: exists ? [claim] : [], has_next: false } }
    if (path === '/claims/{application_id}') return { data: detail }
    if (path === '/portals/{portal_id}')
      return {
        data: {
          portal_id: portalId,
          claimed: false,
          version: 1,
          scholar: {
            name: '李青',
            institutions: [{ name: '示例大学' }],
            research_area: '计算机科学',
          },
        },
      }
    if (path === '/claims/{application_id}/submissions/{material_version}')
      return {
        data: {
          application_id: applicationId,
          material_version: 1,
          statement: '原申请说明',
          evidence: { institution_url: 'https://example.org/person' },
          submitted_at: at,
        },
      }
    throw new Error(`unexpected ${path}`)
  })
  const prepare = vi.fn(
    (_method: string, path: string, options: { body: Record<string, unknown> }) => ({
      send: async () => {
        if (path === '/claims') exists = true
        if (path === '/claims/{application_id}' && conflict) {
          conflict = false
          claim = { ...claim, version: claim.version + 1 }
          detail = { ...detail, claim }
          throw new ApiError(409, 'CONFLICT', crypto.randomUUID())
        }
        if (path === '/claims/{application_id}' && failSave) {
          failSave = false
          throw new ApiError(0, 'NETWORK_ERROR', crypto.randomUUID())
        }
        if (path === '/claims/{application_id}') {
          expect(options.body).toMatchObject({
            expected_version: claim.version,
            expected_draft_version: detail.draft_version,
          })
          detail = {
            ...detail,
            draft_version: (detail.draft_version ?? 0) + 1,
            draft_statement: String(options.body.statement),
            draft_evidence: options.body.evidence as Detail['evidence'],
          }
        }
        if (path === '/claims/{application_id}/submissions') {
          expect(options.body).toMatchObject({
            expected_version: claim.version,
            expected_draft_version: detail.draft_version,
            consent: true,
          })
          claim = {
            ...claim,
            state: 'submitted',
            version: claim.version + 1,
            material_version: state === 'rejected' ? 2 : 1,
            submitted_at: at,
          }
          detail = {
            ...detail,
            claim,
            draft_version: 0,
            statement: String(options.body.statement),
            evidence: options.body.evidence as Detail['evidence'],
            history: [...detail.history, { state: 'submitted', at }],
          }
        }
        if (path === '/claims/{application_id}/withdrawals') {
          expect(options.body.expected_version).toBe(claim.version)
          claim = { ...claim, state: 'withdrawn', version: claim.version + 1 }
          detail = { ...detail, claim }
        }
        return { data: { application_id: applicationId, material_version: claim.material_version } }
      },
    }),
  )
  const api = { get, prepare } as unknown as ReturnType<typeof createAppClient>
  const verify = vi.fn(async () => true)
  const view = render(
    <MemoryRouter
      initialEntries={[
        `/researcher/claims?${existing ? `application_id=${applicationId}` : `portal_id=${portalId}`}`,
      ]}
    >
      <ClaimPage api={api} account={currentAccount} verify={verify} />
    </MemoryRouter>,
  )
  return {
    api,
    currentAccount,
    get,
    prepare,
    verify,
    ...view,
    conflictNext: () => {
      conflict = true
    },
    failSaveNext: () => {
      failSave = true
    },
  }
}

afterEach(cleanup)

it('暂存使用两个版本，正式提交后刷新读取受理进度', async () => {
  const { prepare, verify } = setup()
  await screen.findByLabelText('申请说明')
  fireEvent.change(screen.getByLabelText('申请说明'), { target: { value: '本人任职于示例大学。' } })
  fireEvent.change(screen.getByLabelText('ORCID'), { target: { value: '0000-0000-0000-000X' } })
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('草稿已保存。')
  fireEvent.click(screen.getByLabelText('我确认提交的材料真实，并同意人工核验。'))
  fireEvent.click(screen.getByRole('button', { name: '确认并提交申请' }))
  await screen.findByText(/申请已受理，编号/)
  expect(screen.getAllByText('已提交').length).toBeGreaterThan(0)
  expect(prepare.mock.calls.map((call) => call[1])).toEqual([
    '/claims/{application_id}',
    '/claims/{application_id}/submissions',
  ])
  expect(verify).toHaveBeenCalledTimes(2)
})

it('版本冲突时保留输入，读取最新版本后才允许重试', async () => {
  const { prepare, conflictNext } = setup()
  await screen.findByLabelText('申请说明')
  fireEvent.change(screen.getByLabelText('申请说明'), { target: { value: '尚未保存的说明' } })
  conflictNext()
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('button', { name: '读取最新版本并保留输入' })
  expect((screen.getByLabelText('申请说明') as HTMLTextAreaElement).value).toBe('尚未保存的说明')
  fireEvent.click(screen.getByRole('button', { name: '读取最新版本并保留输入' }))
  await waitFor(() =>
    expect(screen.queryByRole('button', { name: '读取最新版本并保留输入' })).toBeNull(),
  )
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByText('草稿已保存。')
  expect(prepare.mock.calls[1]?.[2].body.expected_version).toBe(2)
})

it('保存结果不明时先核对服务端状态，保留输入且禁止立即重复写入', async () => {
  const { prepare, failSaveNext } = setup()
  await screen.findByLabelText('申请说明')
  fireEvent.change(screen.getByLabelText('申请说明'), { target: { value: '待核对的说明' } })
  failSaveNext()
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }))
  await screen.findByRole('button', { name: '核对操作结果并保留输入' })
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '保存草稿' }).disabled).toBe(true)
  expect((screen.getByLabelText('申请说明') as HTMLTextAreaElement).value).toBe('待核对的说明')
  expect(prepare).toHaveBeenCalledTimes(1)
  fireEvent.click(screen.getByRole('button', { name: '核对操作结果并保留输入' }))
  await waitFor(() =>
    expect(screen.queryByRole('button', { name: '核对操作结果并保留输入' })).toBeNull(),
  )
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '保存草稿' }).disabled).toBe(false)
})

it('驳回后仍显示原因和旧材料，补交沿用申请编号并增加材料版本', async () => {
  const { prepare } = setup('rejected')
  await screen.findByText(/驳回原因：请补充机构主页/)
  fireEvent.click(screen.getByRole('button', { name: '查看第 1 版' }))
  await screen.findByText('原申请说明')
  fireEvent.change(screen.getByLabelText('申请说明'), { target: { value: '补充后的说明' } })
  fireEvent.change(screen.getByLabelText('机构个人主页'), {
    target: { value: 'https://example.org/person' },
  })
  fireEvent.click(screen.getByLabelText('我确认提交的材料真实，并同意人工核验。'))
  fireEvent.click(screen.getByRole('button', { name: '确认并提交申请' }))
  await screen.findByText(/材料版本 2/)
  expect(prepare.mock.calls[0]?.[2].body).toMatchObject({
    expected_version: 4,
    expected_draft_version: 0,
  })
})

it('仅有 DOI 或未确认真实性时不发送，草稿可按版本撤回', async () => {
  const { prepare } = setup()
  await screen.findByLabelText('申请说明')
  fireEvent.change(screen.getByLabelText('申请说明'), { target: { value: '申请说明' } })
  fireEvent.change(screen.getByLabelText('代表作 DOI（辅助材料）'), {
    target: { value: '10.1234/example' },
  })
  fireEvent.click(screen.getByRole('button', { name: '确认并提交申请' }))
  await screen.findByRole('alert')
  expect(prepare).not.toHaveBeenCalled()
  fireEvent.click(screen.getByRole('button', { name: '放弃草稿' }))
  await screen.findByText('申请已撤回。')
  expect(prepare.mock.calls[0]?.[1]).toBe('/claims/{application_id}/withdrawals')
})

it('从门户编号建立草稿并重新读取同一申请', async () => {
  const { prepare } = setup('draft', false)
  await screen.findByText(/学者：李青/)
  fireEvent.click(screen.getByRole('button', { name: '建立认领草稿' }))
  await screen.findByText(/草稿已建立，申请编号/)
  expect(screen.getByText(`申请编号：${applicationId}`)).toBeTruthy()
  expect(prepare.mock.calls[0]?.[1]).toBe('/claims')
  expect(prepare.mock.calls[0]?.[2].body).toEqual({ portal_id: portalId })
})

it('会话重新挂载时仍保留未保存输入，并从服务端恢复最新申请', async () => {
  const { api, currentAccount, verify, unmount } = setup()
  await screen.findByLabelText('申请说明')
  fireEvent.change(screen.getByLabelText('申请说明'), { target: { value: '本地尚未暂存的说明' } })
  unmount()
  render(
    <MemoryRouter initialEntries={[`/researcher/claims?application_id=${applicationId}`]}>
      <ClaimPage api={api} account={currentAccount} verify={verify} />
    </MemoryRouter>,
  )
  await waitFor(() =>
    expect((screen.getByLabelText('申请说明') as HTMLTextAreaElement).value).toBe(
      '本地尚未暂存的说明',
    ),
  )
})

it('拒绝错误证明类型和超过 10 MiB 的证明，不调用上传接口', async () => {
  const { prepare } = setup()
  const picker = await screen.findByLabelText(/上传证明/)
  fireEvent.change(picker, {
    target: { files: [new File(['text'], 'proof.txt', { type: 'text/plain' })] },
  })
  await screen.findByText('证明仅支持 PDF、PNG 或 JPEG。')
  const large = new File([new Uint8Array(10 * 1024 * 1024 + 1)], 'proof.pdf', {
    type: 'application/pdf',
  })
  fireEvent.change(picker, { target: { files: [large] } })
  await screen.findByText('单份证明不能超过 10 MiB。')
  expect(prepare).not.toHaveBeenCalled()
})
