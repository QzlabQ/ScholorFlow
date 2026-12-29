import { randomBytes, randomUUID } from 'node:crypto'
import { spawnSync } from 'node:child_process'
import { expect, test, type Browser, type BrowserContext } from '@playwright/test'

const origin = process.env.SF_REAL_BASE_URL ?? 'https://localhost:5173'
const container = process.env.SF_REAL_DB_CONTAINER ?? ''
const password = process.env.SF_REAL_DB_PASSWORD ?? ''
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

type ClaimReceipt = {
  application_id: string
  portal_id: string
  state: string
  version: number
  material_version: number
}
type Account = { context: BrowserContext; id: string; name: string; secret: string }

function assertUuid(value: string): string {
  if (!uuid.test(value)) throw new Error('测试编号不是 UUID')
  return value
}

function docker(args: string[], input?: string) {
  const result = spawnSync('docker', args, {
    encoding: 'utf8',
    input,
    env: { ...process.env, PGPASSWORD: password },
  })
  if (result.status !== 0) throw new Error(`隔离数据库操作失败：${result.stderr.trim()}`)
  return result.stdout.trim()
}

function sql(statement: string) {
  return docker(
    [
      'exec',
      '-i',
      '-e',
      'PGPASSWORD',
      container,
      'psql',
      '-XqAt',
      '-v',
      'ON_ERROR_STOP=1',
      '-U',
      'sf_migration_test',
      '-d',
      'scholarflow_test',
      '-f',
      '-',
    ],
    statement,
  )
}

// 公开姓名、来源名和路径不能包含疑似电话的连续数字。
function publicMarker() {
  return randomUUID()
    .slice(0, 8)
    .replace(/[0-9]/g, (n) => String.fromCharCode(103 + Number(n)))
}

function portal() {
  const marker = publicMarker()
  const name = `联调学者${marker}`
  const id = sql(`WITH source AS (
    INSERT INTO scholar.data_source(source_name,endpoint,license_note)
    VALUES('issue99-${marker}','https://example.org/people/${marker}','test fixture') RETURNING id
  ), record AS (
    INSERT INTO scholar.source_record(source_id,source_record_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
    SELECT id,'${marker}','https://example.org/people/${marker}',now(),now(),'test fixture',
      'issue99/${marker}',repeat('b',64) FROM source RETURNING id
  ), scholar AS (
    INSERT INTO scholar.scholar(name,is_public) VALUES('${name}',true) RETURNING id
  ), profile AS (
    INSERT INTO scholar.profile_source(scholar_id,record_id,display_allowed)
    SELECT scholar.id,record.id,true FROM scholar CROSS JOIN record RETURNING scholar_id
  ) INSERT INTO scholar.scholar_portal(scholar_id) SELECT scholar_id FROM profile RETURNING id;`)
  return { id: assertUuid(id), name }
}

function advance(applicationId: string) {
  const id = assertUuid(applicationId)
  for (const state of ['verifying', 'reviewing']) {
    sql(`UPDATE scholar.claim_application SET state='${state}',version=version+1 WHERE id='${id}';
      INSERT INTO scholar.audit_log(request_id,object_type,object_id,system_actor,action,after_ref,reason)
      SELECT gen_random_uuid(),'claim',id,'issue99-fixture',state,
        jsonb_build_object('state',state,'version',version),'internal'
      FROM scholar.claim_application WHERE id='${id}';`)
  }
}

async function csrf(context: BrowserContext) {
  const response = await context.request.get(`${origin}/api/v1/sessions/csrf`)
  expect(response.status()).toBe(200)
  return ((await response.json()) as { csrf_token: string }).csrf_token
}

async function write(context: BrowserContext, path: string, data: object, key = randomUUID()) {
  return context.request.post(`${origin}/api/v1${path}`, {
    data,
    headers: {
      Origin: origin,
      'X-CSRF-Token': await csrf(context),
      'Idempotency-Key': key,
      'X-Schema-Version': '1.0',
    },
  })
}

async function register(browser: Browser): Promise<Account> {
  const context = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  const name = `issue99_${randomUUID().slice(0, 8)}`
  const secret = randomUUID()
  const response = await write(context, '/registrations', {
    login_name: name,
    password: secret,
  })
  expect(response.status()).toBe(201)
  const body = (await response.json()) as { account: { account_id: string } }
  return { context, name, secret, id: assertUuid(body.account.account_id) }
}

async function reviewer(browser: Browser): Promise<Account> {
  const account = await register(browser)
  sql(
    `UPDATE scholar.user_account SET roles=ARRAY['reviewer','researcher'] WHERE id='${account.id}';`,
  )
  await account.context.close()
  const context = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  const response = await write(context, '/sessions', {
    login_name: account.name,
    password: account.secret,
    remember_me: false,
  })
  expect(response.status()).toBe(201)
  const current = await context.request.get(`${origin}/api/v1/sessions/current`)
  expect(((await current.json()) as { account: { roles: string[] } }).account.roles).toContain(
    'reviewer',
  )
  return { ...account, context }
}

async function submitted(context: BrowserContext, portalId: string) {
  const created = await write(context, '/claims', { portal_id: portalId })
  expect(created.status()).toBe(201)
  const claim = (await created.json()) as ClaimReceipt
  const response = await write(context, `/claims/${claim.application_id}/submissions`, {
    expected_version: claim.version,
    expected_draft_version: 0,
    statement: '本人任职于示例大学，机构主页列出相关研究经历。',
    evidence: { institution_url: 'https://example.org/people/issue99' },
    consent: true,
  })
  expect(response.status()).toBe(201)
  return (await response.json()) as ClaimReceipt
}

test.beforeAll(async ({ browser }) => {
  if (container !== 'scholarflow-issue99-postgres-test-1' || !password) {
    throw new Error('请只连接 scholarflow-issue99 的隔离 PostgreSQL 容器')
  }
  const project = docker([
    'inspect',
    '-f',
    '{{index .Config.Labels "com.docker.compose.project"}}',
    container,
  ])
  if (project !== 'scholarflow-issue99') throw new Error('数据库容器不属于 Issue #99 隔离项目')
  expect(sql('SELECT current_database();')).toBe('scholarflow_test')
  const sentinel = portal()
  const context = await browser.newContext({ ignoreHTTPSErrors: true })
  try {
    const response = await context.request.get(`${origin}/api/v1/portals/${sentinel.id}`)
    expect(response.status(), '网站后端必须连接上述隔离数据库').toBe(200)
    expect(((await response.json()) as { scholar: { name: string } }).scholar.name).toBe(
      sentinel.name,
    )
  } finally {
    await context.close()
  }
})

async function approvePortal(
  target: ReturnType<typeof portal>,
  applicant: Account,
  approver: Account,
) {
  const portalResponse = await applicant.context.request.get(
    `${origin}/api/v1/portals/${target.id}`,
  )
  expect(portalResponse.status(), await portalResponse.text()).toBe(200)
  const page = await applicant.context.newPage()
  await page.goto(`/researcher/claims?portal_id=${target.id}`)
  await expect(page.getByText(`学者：${target.name}`)).toBeVisible()
  await page.getByRole('button', { name: '建立认领草稿' }).click()
  await page.getByLabel('申请说明').fill('本人任职于示例大学，机构主页列出相关研究经历。')
  await page.getByLabel('机构个人主页').fill('https://example.org/people/issue99')
  await page.getByLabel('我确认提交的材料真实，并同意人工核验。').check()
  await page.getByRole('button', { name: '确认并提交申请' }).click()
  await expect(page.getByText(/申请已受理，编号/)).toBeVisible()
  const id = assertUuid(new URL(page.url()).searchParams.get('application_id') ?? '')
  advance(id)

  const review = await approver.context.newPage()
  await review.goto('/admin/claims')
  await review.getByRole('button', { name: new RegExp(target.name) }).click()
  await expect(review.getByText('状态 reviewing')).toBeVisible()
  await review.getByRole('checkbox', { name: '已核验证据' }).check()
  await review.getByRole('button', { name: '批准', exact: true }).click()
  await review
    .getByRole('dialog', { name: '确认审核决定' })
    .getByRole('button', { name: '确认提交' })
    .click()
  await expect(review.getByText('状态 approved')).toBeVisible()
  await page.reload()
  await expect(page.getByText('已通过', { exact: true }).first()).toBeVisible()
  await expect(page.getByText(/审核说明：审核人确认已核验证据/)).toBeVisible()
  await expect(page.getByText(/驳回原因/)).toHaveCount(0)
  await page.goto(`/scholars/${target.id}`)
  await expect(page.getByRole('link', { name: '管理门户' })).toBeVisible()

  const result = sql(`SELECT count(*) || ',' || count(DISTINCT owner_id) FROM scholar.scholar_portal
      WHERE id='${target.id}' AND owner_id='${applicant.id}';`)
  expect(result).toBe('1,1')
  expect(
    sql(
      `SELECT count(*) FROM scholar.notification_event WHERE target_id='${id}' AND status='approved';`,
    ),
  ).toBe('1')
  expect(
    sql(
      `SELECT count(*) FROM scholar.audit_log WHERE object_type='claim' AND object_id='${id}' AND action='approved';`,
    ),
  ).toBe('1')
  await review.close()
  return page
}

test('E2E-04：申请人提交，审核人批准后取得本人门户管理权', async ({ browser }) => {
  const target = portal()
  const applicant = await register(browser)
  const approver = await reviewer(browser)
  try {
    await approvePortal(target, applicant, approver)
  } finally {
    await applicant.context.close()
    await approver.context.close()
  }
})

test('E2E-05：驳回理由、补交材料及旧版本均可追查', async ({ browser }) => {
  const target = portal()
  const applicant = await register(browser)
  const approver = await reviewer(browser)
  try {
    const initial = await submitted(applicant.context, target.id)
    advance(initial.application_id)
    const review = await approver.context.newPage()
    await review.goto('/admin/claims')
    await review.getByRole('button', { name: new RegExp(target.name) }).click()
    await review.getByRole('checkbox', { name: '已核验证据' }).check()
    await review.getByLabel('驳回理由').fill('请补充学校官网院系教师主页链接')
    await review.getByRole('button', { name: '驳回', exact: true }).click()
    await review
      .getByRole('dialog', { name: '确认审核决定' })
      .getByRole('button', { name: '确认提交' })
      .click()
    await expect(review.getByText('状态 rejected')).toBeVisible()

    const page = await applicant.context.newPage()
    await page.goto(`/researcher/claims?application_id=${initial.application_id}`)
    await expect(page.getByText(/驳回原因：请补充学校官网院系教师主页链接/)).toBeVisible()
    await page.getByLabel('申请说明').fill('补充说明：学校官网院系教师主页可核实本人身份。')
    await page.getByLabel('机构个人主页').fill('https://example.org/people/issue99-updated')
    await page.getByRole('button', { name: '保存草稿' }).click()
    await expect(page.getByText('草稿已保存。')).toBeVisible()
    await expect(page.getByText(/驳回原因：请补充/)).toBeVisible()
    await page.getByLabel('我确认提交的材料真实，并同意人工核验。').check()
    await page.getByRole('button', { name: '确认并提交申请' }).click()
    await expect(page.getByText(/材料版本 2/)).toBeVisible()
    const old = await applicant.context.request.get(
      `${origin}/api/v1/claims/${initial.application_id}/submissions/1`,
    )
    expect(old.status()).toBe(200)
    expect(((await old.json()) as { material_version: number }).material_version).toBe(1)
    expect(
      sql(
        `SELECT count(*) FROM scholar.claim_submission WHERE application_id='${initial.application_id}';`,
      ),
    ).toBe('2')
    expect(
      sql(
        `SELECT count(*) FROM scholar.notification_event WHERE target_id='${initial.application_id}' AND status='rejected';`,
      ),
    ).toBe('1')
  } finally {
    await applicant.context.close()
    await approver.context.close()
  }
})

test('T-22：撤回与批准竞争同一版本，只保留一个决定和事件', async ({ browser }) => {
  const target = portal()
  const applicant = await register(browser)
  const approver = await reviewer(browser)
  try {
    const initial = await submitted(applicant.context, target.id)
    advance(initial.application_id)
    const id = initial.application_id
    const version = Number(sql(`SELECT version FROM scholar.claim_application WHERE id='${id}';`))
    const [withdrawal, approval] = await Promise.all([
      write(applicant.context, `/claims/${id}/withdrawals`, { expected_version: version }),
      write(approver.context, `/claims/${id}/decisions`, {
        expected_version: version,
        decision: 'approved',
        evidence_checked: true,
      }),
    ])
    expect([withdrawal.status(), approval.status()].sort()).toEqual([200, 409])
    const state = sql(`SELECT state FROM scholar.claim_application WHERE id='${id}';`)
    expect(['approved', 'withdrawn']).toContain(state)
    expect(
      sql(
        `SELECT count(*) FROM scholar.notification_event WHERE target_id='${id}' AND status IN ('approved','withdrawn');`,
      ),
    ).toBe('1')
    expect(
      sql(
        `SELECT count(*) FROM scholar.audit_log WHERE object_type='claim' AND object_id='${id}' AND action IN ('approved','withdrawn');`,
      ),
    ).toBe('1')
    expect(
      sql(
        `SELECT count(*) FROM scholar.scholar_portal WHERE id='${target.id}' AND owner_id IS NOT NULL;`,
      ),
    ).toBe(state === 'approved' ? '1' : '0')
  } finally {
    await applicant.context.close()
    await approver.context.close()
  }
})

test('T-22：撤回先行与批准先行都拒绝过期版本', async ({ browser }) => {
  for (const first of ['withdrawn', 'approved'] as const) {
    const target = portal()
    const applicant = await register(browser)
    const approver = await reviewer(browser)
    try {
      const claim = await submitted(applicant.context, target.id)
      advance(claim.application_id)
      const id = claim.application_id
      const version = Number(sql(`SELECT version FROM scholar.claim_application WHERE id='${id}';`))
      const withdraw = () =>
        write(applicant.context, `/claims/${id}/withdrawals`, { expected_version: version })
      const approve = () =>
        write(approver.context, `/claims/${id}/decisions`, {
          expected_version: version,
          decision: 'approved',
          evidence_checked: true,
        })
      const winner = await (first === 'withdrawn' ? withdraw() : approve())
      expect(winner.status()).toBe(200)
      const loser = await (first === 'withdrawn' ? approve() : withdraw())
      expect(loser.status()).toBe(409)
      expect(sql(`SELECT state FROM scholar.claim_application WHERE id='${id}';`)).toBe(first)
      expect(sql(`SELECT count(*) FROM scholar.notification_event WHERE target_id='${id}';`)).toBe(
        '1',
      )
      expect(
        sql(
          `SELECT count(*) FROM scholar.scholar_portal WHERE id='${target.id}' AND owner_id IS NOT NULL;`,
        ),
      ).toBe(first === 'approved' ? '1' : '0')
      const latest = await applicant.context.request.get(`${origin}/api/v1/claims/${id}`)
      expect(((await latest.json()) as { claim: ClaimReceipt }).claim.state).toBe(first)
    } finally {
      await applicant.context.close()
      await approver.context.close()
    }
  }
})

test('T-22：双审核人竞争且普通用户与本人不得越权', async ({ browser }) => {
  const target = portal()
  const applicant = await register(browser)
  const other = await register(browser)
  const first = await reviewer(browser)
  const second = await reviewer(browser)
  try {
    const claim = await submitted(applicant.context, target.id)
    advance(claim.application_id)
    const id = claim.application_id
    const version = Number(sql(`SELECT version FROM scholar.claim_application WHERE id='${id}';`))
    const privateMaterial = await other.context.request.get(
      `${origin}/api/v1/claims/${id}/submissions/1`,
    )
    expect(privateMaterial.status()).toBe(404)
    const otherDecision = await write(other.context, `/claims/${id}/decisions`, {
      expected_version: version,
      decision: 'approved',
      evidence_checked: true,
    })
    expect(otherDecision.status()).toBe(403)
    const ownDecision = await write(applicant.context, `/claims/${id}/decisions`, {
      expected_version: version,
      decision: 'approved',
      evidence_checked: true,
    })
    expect(ownDecision.status()).toBe(403)
    const approve = (context: BrowserContext) =>
      write(context, `/claims/${id}/decisions`, {
        expected_version: version,
        decision: 'approved',
        evidence_checked: true,
      })
    const responses = await Promise.all([approve(first.context), approve(second.context)])
    expect(responses.map((response) => response.status()).sort()).toEqual([200, 409])
    expect(
      sql(
        `SELECT count(*) FROM scholar.scholar_portal WHERE id='${target.id}' AND owner_id='${applicant.id}';`,
      ),
    ).toBe('1')
    expect(
      sql(
        `SELECT count(*) FROM scholar.notification_event WHERE target_id='${id}' AND status='approved';`,
      ),
    ).toBe('1')
    expect(
      sql(
        `SELECT count(*) FROM scholar.audit_log WHERE object_type='claim' AND object_id='${id}' AND action='approved';`,
      ),
    ).toBe('1')
  } finally {
    await applicant.context.close()
    await other.context.close()
    await first.context.close()
    await second.context.close()
  }
})

test('T-15：提交与决定重放只产生一个材料版本和一条通知', async ({ browser }) => {
  const target = portal()
  const applicant = await register(browser)
  const approver = await reviewer(browser)
  try {
    const created = await write(applicant.context, '/claims', { portal_id: target.id })
    expect(created.status()).toBe(201)
    const claim = (await created.json()) as ClaimReceipt
    const payload = {
      expected_version: claim.version,
      expected_draft_version: 0,
      statement: '本人任职于示例大学，机构主页列出相关研究经历。',
      evidence: { institution_url: 'https://example.org/people/issue99' },
      consent: true,
    }
    const submissionKey = randomUUID()
    const firstSubmission = await write(
      applicant.context,
      `/claims/${claim.application_id}/submissions`,
      payload,
      submissionKey,
    )
    expect(firstSubmission.status()).toBe(201)
    const replaySubmission = await write(
      applicant.context,
      `/claims/${claim.application_id}/submissions`,
      payload,
      submissionKey,
    )
    expect(replaySubmission.status()).toBe(201)
    expect(await replaySubmission.json()).toMatchObject({
      application_id: claim.application_id,
      state: 'submitted',
      version: 2,
      material_version: 1,
    })
    expect(
      sql(
        `SELECT count(*) FROM scholar.claim_submission WHERE application_id='${claim.application_id}';`,
      ),
    ).toBe('1')
    advance(claim.application_id)
    const version = Number(
      sql(`SELECT version FROM scholar.claim_application WHERE id='${claim.application_id}';`),
    )
    const decision = { expected_version: version, decision: 'approved', evidence_checked: true }
    const decisionKey = randomUUID()
    const firstDecision = await write(
      approver.context,
      `/claims/${claim.application_id}/decisions`,
      decision,
      decisionKey,
    )
    expect(firstDecision.status()).toBe(200)
    const replayDecision = await write(
      approver.context,
      `/claims/${claim.application_id}/decisions`,
      decision,
      decisionKey,
    )
    expect(replayDecision.status()).toBe(200)
    expect(await replayDecision.json()).toMatchObject({
      application_id: claim.application_id,
      state: 'approved',
      material_version: 1,
    })
    expect(
      sql(
        `SELECT count(*) FROM scholar.notification_event WHERE target_id='${claim.application_id}' AND status='approved';`,
      ),
    ).toBe('1')
    const stale = await write(approver.context, `/claims/${claim.application_id}/decisions`, {
      expected_version: version,
      decision: 'approved',
      evidence_checked: true,
    })
    expect(stale.status()).toBe(409)
  } finally {
    await applicant.context.close()
    await approver.context.close()
  }
})

test('T-15：证明只允许申请人及获授权审核人读取', async ({ browser }) => {
  const target = portal()
  const applicant = await register(browser)
  const stranger = await register(browser)
  const approver = await reviewer(browser)
  try {
    const created = await write(applicant.context, '/claims', { portal_id: target.id })
    expect(created.status()).toBe(201)
    const claim = (await created.json()) as ClaimReceipt
    const upload = await applicant.context.request.post(
      `${origin}/api/v1/claims/${claim.application_id}/attachments`,
      {
        headers: {
          Origin: origin,
          'X-CSRF-Token': await csrf(applicant.context),
          'Idempotency-Key': randomUUID(),
          'X-Schema-Version': '1.0',
        },
        multipart: {
          file: {
            name: 'synthetic.pdf',
            mimeType: 'application/pdf',
            buffer: Buffer.concat([Buffer.from('%PDF-1.4\n'), randomBytes(32)]),
          },
        },
      },
    )
    expect(upload.status()).toBe(201)
    const attachment = assertUuid(
      ((await upload.json()) as { attachment_id: string }).attachment_id,
    )
    const path = `${origin}/api/v1/claims/${claim.application_id}/attachments/${attachment}`
    expect((await applicant.context.request.get(path)).status()).toBe(200)
    expect([403, 404]).toContain((await stranger.context.request.get(path)).status())
    expect([403, 404]).toContain((await approver.context.request.get(path)).status())
    expect(
      sql(
        `SELECT count(*) FROM scholar.claim_attachment WHERE id='${attachment}' AND application_id='${claim.application_id}';`,
      ),
    ).toBe('1')
  } finally {
    await applicant.context.close()
    await stranger.context.close()
    await approver.context.close()
  }
})

function sharedPaper(first: string, second: string) {
  const id = randomUUID()
  const source = randomUUID()
  const marker = publicMarker()
  const title = '合著论文' + marker
  sql(`BEGIN;
 SET LOCAL search_path=scholar,pg_catalog;
 SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
 set_config('sf.system_actor','issue100-fixture',true),set_config('sf.reason','synthetic',true);
 WITH src AS (
 INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled)
 VALUES ('issue100-${marker}','https://example.org/papers','synthetic',now(),true) RETURNING id
 ) INSERT INTO source_record(id,source_id,source_record_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
 SELECT '${source}',id,'${id}','https://example.org/papers/${marker}',now(),now(),'synthetic','issue100/${id}',repeat('a',64) FROM src;
 INSERT INTO achievement(id,type,title,title_normalized,primary_source_id,year,review_status,visibility)
 VALUES ('${id}','paper','${title}','${title}','${source}',2024,'reviewed','public');
 INSERT INTO achievement_source(achievement_id,record_id) VALUES ('${id}','${source}');
 INSERT INTO paper(achievement_id,doi) VALUES ('${id}','10.1000/${id}');
 INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed)
 SELECT '${id}',s.name,CASE WHEN p.id='${assertUuid(first)}' THEN 1 ELSE 2 END,s.id,true
 FROM scholar_portal p JOIN scholar s ON s.id=p.scholar_id WHERE p.id IN ('${first}','${assertUuid(second)}');
 COMMIT;`)
  return { id, title }
}

test('E2E-06 合著者隐藏本人展示项不改变另一门户、署名和正式成果', async ({ browser, page }) => {
  const first = portal(),
    second = portal()
  const paper = sharedPaper(first.id, second.id)
  const snapshot = () =>
    sql(`SELECT row_to_json(a) FROM scholar.achievement a WHERE id='${paper.id}';
 SELECT row_to_json(c) FROM scholar.contribution c WHERE achievement_id='${paper.id}' ORDER BY position_no;`)
  const before = snapshot()
  expect(before.split('\n')).toHaveLength(3)
  const a = await register(browser),
    b = await register(browser),
    reviewerAccount = await reviewer(browser)
  try {
    const left = await approvePortal(first, a, reviewerAccount)
    const right = await approvePortal(second, b, reviewerAccount)
    for (const owner of [left, right]) {
      await owner.goto('/researcher/works')
      await owner.getByLabel('成果编号').fill(paper.id)
      await owner.getByRole('button', { name: '核对代表作' }).click()
      await owner.getByLabel('代表作展示说明').fill(paper.title)
      await owner.getByRole('button', { name: '保存展示项' }).click()
      await expect(owner.getByText(/已保存展示设置/)).toBeVisible()
    }
    async function visible(id: string) {
      await page.goto('/scholars/' + id)
      await expect(page.getByRole('heading', { name: paper.title })).toBeVisible()
      await expect(page.getByText(/公开成果 1 项/)).toBeVisible()
    }
    await visible(first.id)
    await visible(second.id)
    await left.getByRole('button', { name: '编辑展示' }).click()
    await left.getByLabel('仅从本人主页隐藏').check()
    await left.getByRole('button', { name: '保存并隐藏' }).click()
    await expect(left.getByText('已从本人主页隐藏该成果。')).toBeVisible()
    await page.goto('/scholars/' + first.id)
    await expect(page.getByText('暂无公开成果')).toBeVisible()
    await expect(page.getByRole('heading', { name: paper.title })).toHaveCount(0)
    await visible(second.id)
    await page.goto('/achievements/' + paper.id)
    await expect(page.getByRole('heading', { name: paper.title })).toBeVisible()
    for (const author of [first, second])
      await expect(page.getByText(author.name, { exact: true }).first()).toBeVisible()
    expect(snapshot()).toBe(before)
    expect(
      sql(
        `SELECT portal_id,visibility,version FROM scholar.portal_item WHERE achievement_id='${paper.id}' ORDER BY version DESC;`,
      ),
    ).toBe(first.id + '|private|2\n' + second.id + '|public|1')
  } finally {
    await Promise.all([a, b, reviewerAccount].map((account) => account.context.close()))
  }
})
