import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { components } from '@/api/generated/schema'
import { AppRoutes } from '@/routes/AppRoutes'

type Schema = components['schemas']
type Role = Schema['Account']['roles'][number]
type Scenario =
  | 'merge'
  | 'signature'
  | 'conflict'
  | 'stale'
  | 'insufficient'
  | 'offline'
  | 'changed'
  | 'missing'
  | 'wrong-target'
  | 'undo-conflict'
  | 'first-version'
  | 'revised'

const list = '/api/v1/match-candidates'
const id = crypto.randomUUID()
const detail = list + '/' + id
const left = crypto.randomUUID()
const right = crypto.randomUUID()
const mergeId = crypto.randomUUID()
const reason = '已核对原始资料和双方标识'
const versions = { left_version: 2, right_version: 4, algorithm_version: 'match-v1' }
const dialog = HTMLDialogElement.prototype
const { showModal, close } = dialog

beforeEach(() => {
  vi.stubEnv('VITE_API_MOCK', undefined)
  dialog.showModal = function () {
    this.open = true
  }
  dialog.close = function () {
    this.open = false
  }
})

afterEach(() => {
  cleanup()
  Object.assign(dialog, { showModal, close })
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})

function fixture(scenario: Scenario): Omit<Schema['MatchDetail'], 'request_id' | 'schema_version'> {
  const signature = scenario === 'signature'
  const conflict = scenario === 'conflict'
  const insufficient = scenario === 'insufficient'
  const original = {
    authors: ['李明'],
    institutions: ['第一大学'],
    identifiers: signature
      ? [{ type: 'ORCID', value: '0000-0002-1825-0097' }]
      : [{ type: 'DOI', value: '10.1000/abc' }],
    affiliations: [],
    year: 2024,
  }
  const leftLabel = signature ? '李明' : '图谱研究'
  const rightLabel = signature ? '李明教授' : '图谱研究（修订版）'
  return {
    candidate: {
      candidate_id: id,
      entity_type: signature ? 'contribution_scholar' : 'achievement',
      left_id: left,
      right_id: right,
      decision: 'pending',
      score: insufficient ? null : 0.94,
      evidence_level: insufficient ? 'low_confidence' : conflict ? 'conflict' : 'high',
      algorithm_version: versions.algorithm_version,
    },
    left_label: leftLabel,
    right_label: rightLabel,
    left_original: {
      ...original,
      authors: insufficient ? [] : original.authors,
      object_id: left,
      kind: signature ? 'contribution' : 'achievement',
      label: leftLabel,
      version: scenario === 'first-version' || scenario === 'revised' ? 0 : 2,
      source_name: '馆藏目录',
    },
    right_original: {
      ...original,
      identifiers: conflict ? [{ type: 'DOI', value: '10.1000/xyz' }] : original.identifiers,
      object_id: right,
      kind: signature ? 'scholar' : 'achievement',
      label: rightLabel,
      version: 4,
      source_name: '机构目录',
    },
    left_version: scenario === 'first-version' ? 1 : scenario === 'stale' ? 3 : 2,
    right_version: 4,
    missing_left: insufficient ? ['authors'] : [],
    missing_right: [],
    evidence_summary: '比对两端的原始资料',
    feature_scores: insufficient ? [] : [{ feature: signature ? 'name' : 'title', score: 0.96 }],
    conflicts: conflict ? ['DOI'] : [],
  }
}

// 只模拟服务端，经过实际会话、路由和接口响应校验。
function open(scenario: Scenario = 'merge', role: Role = 'reviewer') {
  const data = fixture(scenario)
  const account: Schema['Account'] = {
    account_id: crypto.randomUUID(),
    login_name: 'review88',
    roles: [role],
  }
  const csrf = crypto.randomUUID()
  const expiresAt = new Date(Date.now() + 7200000).toISOString()
  const reads: URL[] = []
  const writes: { path: string; key: string | null; body: unknown }[] = []
  const transport: typeof fetch = async (input, init) => {
    const url = new URL(String(input), location.origin)
    const path = url.pathname
    const headers = new Headers(init?.headers)
    const request_id = headers.get('X-Request-Id') ?? ''
    function reply(body: object, status = 200) {
      return Response.json(
        { request_id, schema_version: '1.0', ...body },
        {
          status,
          headers: {
            'X-Request-Id': request_id,
            'X-Schema-Version': '1.0',
            'Cache-Control': 'no-store',
          },
        },
      )
    }
    if (path === '/api/v1/sessions/current') return reply({ account, expires_at: expiresAt })
    if (path === '/api/v1/sessions/csrf') return reply({ csrf_token: csrf })
    if (init?.method === 'GET') {
      reads.push(url)
      if (path === detail) {
        if (scenario === 'missing')
          return reply({ code: 'SERVICE_UNAVAILABLE', message: '原件不完整' }, 503)
        if (scenario === 'wrong-target') data.right_original.object_id = left
        return reply(data)
      }
      if (path !== list) throw new Error(path)
      const filter = url.searchParams.get('decision')
      const items = !filter || filter === data.candidate.decision ? [data.candidate] : []
      return reply({ items, total: items.length, page: 1, page_size: 20, has_next: false })
    }
    if (init?.method !== 'POST' || headers.get('X-CSRF-Token') !== csrf) throw new Error(path)
    const body = JSON.parse(String(init.body))
    writes.push({ path, key: headers.get('Idempotency-Key'), body })
    if (path === '/api/v1/merges/' + mergeId + '/reversals') {
      if (scenario === 'undo-conflict')
        return reply({ code: 'CONFLICT', message: '合并后有修订' }, 409)
      return reply({ merge_id: mergeId, master_id: right, restored_id: left, record_version: 8 })
    }
    if (path !== detail + '/decisions') throw new Error(path)
    if (writes.length === 1 && scenario === 'offline') throw new TypeError('网络中断')
    if (scenario === 'changed') {
      data.left_version++
      return reply({ code: 'CONFLICT', message: '版本冲突' }, 409)
    }
    data.candidate.decision = body.decision
    const candidate = data.candidate
    if (candidate.decision === 'rejected') return reply({ candidate })
    if (scenario === 'signature') return reply({ candidate, record_version: 3 })
    return reply({ candidate, merge_id: mergeId, record_version: 7 })
  }
  vi.stubGlobal('fetch', transport)
  render(
    <MemoryRouter initialEntries={['/admin/matches']}>
      <AppRoutes />
    </MemoryRouter>,
  )
  return { account, reads, writes }
}

async function click(name: string) {
  fireEvent.click(await screen.findByRole('button', { name }))
}

async function confirm(name: string) {
  const prompt = await screen.findByRole('alertdialog')
  fireEvent.click(within(prompt).getByRole('button', { name }))
}

async function inspect() {
  await click('查看详情')
  const field = await screen.findByRole('textbox', { name: /核实理由/ })
  fireEvent.change(field, { target: { value: reason } })
}

function keepRight() {
  fireEvent.click(screen.getByRole('radio', { name: /保留右侧/ }))
}

it.each(['researcher', 'collector'] as const)('T-04 %s 直接访问也不能读取候选', async (role) => {
  const { reads, writes } = open('merge', role)
  await screen.findByText('当前账号无权访问此页面')
  expect([...reads, ...writes]).toHaveLength(0)
})

it('T-06、T-17 管理员核对双方原件后选择保留对象，撤销使用合并回执和新版号', async () => {
  const { reads, writes } = open('merge', 'admin')
  await inspect()
  expect(reads[0]?.searchParams.get('decision')).toBe('pending')
  expect(reads[0]?.searchParams.get('page')).toBe('1')
  expect(reads[0]?.searchParams.get('page_size')).toBe('20')
  const comparison = within(screen.getByRole('table', { name: '两端原件比对' }))
  expect(comparison.getByText('馆藏目录')).toBeTruthy()
  expect(comparison.getByText('机构目录')).toBeTruthy()
  expect(screen.getByText('匹配分 0.9400')).toBeTruthy()
  expect(screen.getByText('0.9600')).toBeTruthy()
  expect(screen.getByText(/算法 match-v1/)).toBeTruthy()
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '合并对象' }).disabled).toBe(true)
  keepRight()
  await click('合并对象')
  await confirm('取消')
  expect(writes).toHaveLength(0)
  await click('合并对象')
  await confirm('确认合并')
  await click('撤销合并')
  expect(writes[0]).toMatchObject({ path: detail + '/decisions' })
  expect(writes[0]?.body).toEqual({ ...versions, decision: 'accepted', reason, master_id: right })
  const undo = '原件实际属于不同成果'
  fireEvent.change(await screen.findByRole('textbox', { name: /撤销理由/ }), {
    target: { value: undo },
  })
  await click('提交撤销')
  expect(writes).toHaveLength(1)
  await confirm('确认撤销')
  await screen.findByText(new RegExp('合并已撤销.*' + left))
  expect(writes).toHaveLength(2)
  expect(writes[1]?.path).toBe('/api/v1/merges/' + mergeId + '/reversals')
  expect(writes[1]?.body).toEqual({ reason: undo, expected_version: 7 })
})

it('T-28 确认署名不显示合并控件，也不指定保留对象或采用字段', async () => {
  const { writes } = open('signature')
  await inspect()
  expect(screen.queryByRole('radio', { name: /保留/ })).toBeNull()
  expect(screen.queryByRole('button', { name: '合并对象' })).toBeNull()
  await click('确认署名')
  await confirm('确认署名')
  await waitFor(() => expect(writes).toHaveLength(1))
  expect(writes[0]?.body).toEqual({ ...versions, decision: 'accepted', reason })
})

it('T-04 标识冲突时不能直接合并，驳回不携带合并字段', async () => {
  const { writes } = open('conflict')
  await inspect()
  const choice = screen.queryByRole('radio', { name: /保留右侧/ })
  if (choice) fireEvent.click(choice)
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '合并对象' }).disabled).toBe(true)
  await click('驳回候选')
  await confirm('确认驳回')
  await waitFor(() => expect(writes).toHaveLength(1))
  expect(writes[0]?.body).toEqual({ ...versions, decision: 'rejected', reason })
})

it('原件比对时尚未建档，首次建档后按正式版本提交', async () => {
  const { writes } = open('first-version')
  await inspect()
  keepRight()
  await click('合并对象')
  await confirm('确认合并')
  await screen.findByText(new RegExp(mergeId))
  expect(writes[0]?.body).toMatchObject({ left_version: 1, right_version: 4 })
})

it.each(['insufficient', 'stale', 'revised'] as const)(
  '证据不足或版本已变时阻止采纳（%s）',
  async (state) => {
    const { writes } = open(state)
    await inspect()
    const choice = screen.queryByRole('radio', { name: /保留右侧/ })
    if (choice) fireEvent.click(choice)
    const merge = screen.getByRole<HTMLButtonElement>('button', { name: '合并对象' })
    expect(merge.disabled).toBe(true)
    fireEvent.click(merge)
    expect(screen.queryByRole('alertdialog')).toBeNull()
    expect(writes).toHaveLength(0)
  },
)

it('确认前角色被撤下，不再提交审核决定', async () => {
  const { writes, account } = open()
  await inspect()
  await click('驳回候选')
  account.roles = ['researcher']
  await confirm('确认驳回')
  await screen.findByText('当前账号无权访问此页面')
  expect(writes).toHaveLength(0)
})

it('409 后重新读取证据、保留理由，不自动重发旧决定', async () => {
  const { reads, writes } = open('changed')
  await inspect()
  keepRight()
  await click('合并对象')
  await confirm('确认合并')
  await waitFor(() =>
    expect(reads.filter((url) => url.pathname === detail).length).toBeGreaterThan(1),
  )
  await screen.findByText('2 / 3')
  expect(screen.getByDisplayValue(reason)).toBeTruthy()
  expect(writes).toHaveLength(1)
  expect(screen.queryByRole('alertdialog')).toBeNull()
})

it('断网后按原内容与原请求键重试，审核人不能撤销合并', async () => {
  const { writes } = open('offline')
  await inspect()
  keepRight()
  await click('合并对象')
  await confirm('确认合并')
  await click('重试本次提交')
  await screen.findByText(new RegExp(mergeId))
  expect(writes).toHaveLength(2)
  expect(writes[0]?.key).toBeTruthy()
  expect(writes[1]).toEqual(writes[0])
  expect(screen.queryByRole('button', { name: '撤销合并' })).toBeNull()
})

it.each(['missing', 'wrong-target'] as const)(
  '原件不可用或串号时不显示决定表单（%s）',
  async (scenario) => {
    const { writes } = open(scenario)
    await click('查看详情')
    await screen.findByText(/未能读取完整证据/)
    expect(screen.queryByRole('textbox', { name: '核实理由' })).toBeNull()
    expect(writes).toHaveLength(0)
  },
)

it('按状态筛选，审核人不能使用管理员的回执入口', async () => {
  const { reads } = open()
  await screen.findByRole('button', { name: '查看详情' })
  expect(screen.queryByRole('button', { name: '凭回执撤销合并' })).toBeNull()
  fireEvent.change(screen.getByRole('combobox', { name: '处理状态' }), {
    target: { value: 'accepted' },
  })
  await screen.findByText('没有符合当前状态的候选。')
  expect(reads.at(-1)?.searchParams.get('decision')).toBe('accepted')
})

it('凭回执撤销时检查编号与版本，有后续修订则停止', async () => {
  const { writes } = open('undo-conflict', 'admin')
  await click('凭回执撤销合并')
  const submit = screen.getByRole<HTMLButtonElement>('button', { name: '提交撤销' })
  fireEvent.change(screen.getByLabelText('撤销理由'), { target: { value: reason } })
  fireEvent.change(screen.getByLabelText('保留对象版本'), { target: { value: '7' } })
  expect(submit.disabled).toBe(true)
  fireEvent.change(screen.getByLabelText('合并编号'), { target: { value: mergeId } })
  fireEvent.click(submit)
  await confirm('确认撤销')
  await screen.findByText(/已有后续修订|合并后有修订/)
  expect(writes).toHaveLength(1)
  expect(screen.queryByText(/合并已撤销/)).toBeNull()
})
