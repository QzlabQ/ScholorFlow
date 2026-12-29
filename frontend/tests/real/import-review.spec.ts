import { randomUUID } from 'node:crypto'
import { spawnSync } from 'node:child_process'
import { expect, test, type Browser, type BrowserContext } from '@playwright/test'

const origin = process.env.SF_REAL_BASE_URL ?? 'https://localhost:5173'
const container = 'scholarflow-issue101-postgres-test-1'
const password = process.env.SF_REAL_DB_PASSWORD ?? ''
test.setTimeout(90_000)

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
      'sf_bootstrap',
      '-d',
      'scholarflow_test',
      '-f',
      '-',
    ],
    statement,
  )
}

async function csrf(context: BrowserContext) {
  const response = await context.request.get(`${origin}/api/v1/sessions/csrf`)
  expect(response.status()).toBe(200)
  return ((await response.json()) as { csrf_token: string }).csrf_token
}

async function write(context: BrowserContext, path: string, data: object) {
  return context.request.post(`${origin}/api/v1${path}`, {
    data,
    headers: {
      Origin: origin,
      'X-CSRF-Token': await csrf(context),
      'Idempotency-Key': randomUUID(),
      'X-Schema-Version': '1.0',
    },
  })
}

async function administrator(browser: Browser) {
  const context = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  const login = `issue101_${randomUUID().slice(0, 8)}`
  const secret = randomUUID()
  const registration = await write(context, '/registrations', {
    login_name: login,
    password: secret,
  })
  expect(registration.status()).toBe(201)
  const id = ((await registration.json()) as { account: { account_id: string } }).account.account_id
  sql(
    `UPDATE scholar.user_account SET roles=ARRAY['admin','reviewer','collector','researcher'] WHERE id='${id}';`,
  )
  await context.close()
  const staff = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
  const session = await write(staff, '/sessions', {
    login_name: login,
    password: secret,
    remember_me: false,
  })
  expect(session.status()).toBe(201)
  return staff
}

test.beforeAll(async () => {
  if (!password) throw new Error('请设置 SF_REAL_DB_PASSWORD，连接 Issue #101 隔离数据库')
  expect(
    docker(['inspect', '-f', '{{index .Config.Labels "com.docker.compose.project"}}', container]),
  ).toBe('scholarflow-issue101')
  expect(sql('SELECT current_database()')).toBe('scholarflow_test')
  expect(
    sql("SELECT count(*) FROM information_schema.tables WHERE table_schema='scholar'"),
  ).not.toBe('0')
  expect(
    sql(
      "SELECT count(*) FROM pg_stat_activity WHERE datname='scholarflow_test' AND usename='sf_web_test' AND state IS NOT NULL",
    ),
  ).not.toBe('0')
  const search = docker([
    'inspect',
    '-f',
    '{{index .Config.Labels "com.docker.compose.project"}}',
    'scholarflow-issue101-search-test-1',
  ])
  expect(search).toBe('scholarflow-issue101')
  const health = await fetch(
    `http://127.0.0.1:${process.env.SF_REAL_API_PORT ?? '8080'}/actuator/health`,
  )
  expect(health.ok).toBeTruthy()
})

function importMarker(uuid: string) {
  // 连续七位数字会触发联系方式保护，两个四位片段之间用字母隔开。
  return `${uuid.slice(0, 4)}x${uuid.slice(4, 8)}`
}

test('来源标识用字母隔开七位或八位连续数字', () => {
  expect(importMarker('c6145770')).toBe('c614x5770')
  expect(importMarker('12345678')).toBe('1234x5678')
})

test('E2E-07：浏览器导入、人工合并、审核公开并检索', async ({ browser }) => {
  const staff = await administrator(browser)
  const page = await staff.newPage()
  const marker = importMarker(randomUUID())
  const title = `联调论文${marker.slice(0, 4)}甲`
  const names = [`联调目录甲${marker}`, `联调目录乙${marker}`]
  const taskIds: string[] = []
  const sourceIds: string[] = []
  const importIds: string[] = []
  const sentinel = `联调哨兵${marker}`
  const sentinelId = sql(
    `INSERT INTO scholar.data_source(source_name,endpoint,license_note) VALUES('${sentinel}','文件导入，隔离归属核查','合成文件') RETURNING id;`,
  )
  const sentinelResponse = await staff.request.get(`${origin}/api/v1/sources/${sentinelId}`)
  expect(sentinelResponse.status(), '网站后端必须连接 Issue #101 隔离数据库').toBe(200)
  expect(
    ((await sentinelResponse.json()) as { source: { source_name: string } }).source.source_name,
  ).toBe(sentinel)
  const rows = [
    `source_name,file_version,source_record_id,source_url,title,authors,year,doi\n${names[0]},v1,001,https://example.invalid/a/1,,林甲|周乙,2024,10.1000/abc\n${names[0]},v1,002,,无出处论文,林甲|周乙,2024,10.1000/no-url\n${names[0]},v1,003,https://example.invalid/a/3,${title},林甲|周乙,2024,doi:10.1000/abc\n`,
    `source_name,file_version,source_record_id,source_url,title,authors,year,doi\n${names[1]},v1,004,https://example.invalid/b/4,${title},林甲|周乙,2024, HTTPS://DOI.ORG/10.1000/ABC \n`,
  ]
  try {
    for (let i = 0; i < names.length; i++) {
      await page.goto('/admin/sources')
      await page.getByRole('button', { name: '登记来源' }).click()
      await page.getByLabel('来源名称').fill(names[i]!)
      await page.getByLabel('读取入口').fill(`文件导入，${names[i]}`)
      await page.getByLabel('许可说明').fill('获准用于隔离联调的合成文件')
      await page.getByLabel('许可核验时间（本地时间）').fill('2024-01-01T00:00:00')
      await page.getByLabel('启用来源').check()
      await page.getByRole('button', { name: '登记来源', exact: true }).last().click()
      await page.getByRole('button', { name: '确认登记来源' }).click()
      await expect(page.getByRole('heading', { name: '文件导入' })).toBeVisible()
      const sourceId = sql(`SELECT id FROM scholar.data_source WHERE source_name='${names[i]}';`)
      expect(sourceId).toMatch(/^[0-9a-f-]{36}$/)
      sourceIds.push(sourceId)
      await page.getByLabel('选择文件').setInputFiles({
        name: `issue101-${i}.csv`,
        mimeType: 'text/csv',
        buffer: Buffer.from(rows[i]!),
      })
      await page.getByRole('button', { name: '上传文件' }).click()
      await page.getByRole('button', { name: '确认上传' }).click()
      const receipt = page.getByRole('status').filter({ hasText: '文件编号' })
      await expect(receipt).toBeVisible()
      const importId = (await receipt.innerText()).match(/文件编号 ([0-9a-f-]{36})/)?.[1]
      expect(importId).toBeTruthy()
      importIds.push(importId!)
      await page.goto('/admin/tasks')
      await page.getByRole('button', { name: '新建任务' }).click()
      await page.getByLabel('任务名称').fill(`issue101-${marker}-${i}`)
      for (let next = 2; next <= 20; next++) {
        if (await page.getByLabel('获准来源').locator(`option[value="${sourceId}"]`).count()) break
        await page.getByRole('button', { name: '下一页' }).click()
        await expect(page.getByRole('navigation', { name: '分页' })).toContainText(`第 ${next} 页`)
      }
      await page.getByLabel('获准来源').selectOption(sourceId)
      await page.getByLabel('读取模式').selectOption('file')
      await page.getByLabel('文件编号').fill(importId!)
      await page.getByRole('button', { name: '创建任务' }).click()
      await expect(page.getByRole('dialog', { name: '任务进度' })).toBeVisible()
      const taskId = (await page.getByRole('dialog', { name: '任务进度' }).innerText()).match(
        /任务编号 ([0-9a-f-]{36})/,
      )?.[1]
      expect(taskId).toBeTruthy()
      taskIds.push(taskId!)
      expect(
        sql(
          `SELECT count(*) FROM scholar.collection_task WHERE source_id='${sourceId}' AND scope->>'import_id'='${importId}';`,
        ),
      ).toBe('1')
    }
    await expect
      .poll(() =>
        sql(
          `SELECT count(*) FROM scholar.collection_task WHERE name LIKE 'issue101-${marker}-%' AND state='success';`,
        ),
      )
      .toBe('2')
    expect(
      sql(
        `SELECT count(*) FROM scholar.processing_entry e JOIN scholar.processing_batch b ON b.id=e.batch_id JOIN scholar.collection_task t ON t.id=b.task_id WHERE t.name LIKE 'issue101-${marker}-%' AND e.result='rejected';`,
      ),
    ).toBe('2')
    expect(
      sql(
        `SELECT count(*) FROM scholar.processing_entry e JOIN scholar.processing_batch b ON b.id=e.batch_id WHERE b.task_id='${taskIds[0]}' AND e.result='accepted';`,
      ),
    ).toBe('1')
    expect(
      sql(
        `SELECT count(*) FROM scholar.processing_entry e JOIN scholar.processing_batch b ON b.id=e.batch_id WHERE b.task_id='${taskIds[1]}' AND e.result='accepted';`,
      ),
    ).toBe('1')
    await page.goto(`/?q=${encodeURIComponent(title)}`)
    await page.getByRole('button', { name: '检索', exact: true }).click()
    await expect(page.getByRole('heading', { name: /共找到 0 项成果/ })).toBeVisible()
    expect(
      sql(
        `SELECT count(*) FROM scholar.achievement WHERE title='${title}' AND visibility='public';`,
      ),
    ).toBe('0')
    const candidateId = sql(
      `SELECT c.id FROM scholar.match_candidate c JOIN scholar.achievement a ON a.id=c.left_id JOIN scholar.achievement b ON b.id=c.right_id WHERE c.entity_type='achievement' AND c.decision='pending' AND a.title='${title}' AND b.title='${title}' LIMIT 1;`,
    )
    expect(candidateId).toMatch(/^[0-9a-f-]{36}$/)
    const candidate = await staff.request.get(`${origin}/api/v1/match-candidates/${candidateId}`)
    expect(candidate.status()).toBe(200)
    const detail = (await candidate.json()) as {
      candidate: { algorithm_version: string; left_id: string; right_id: string }
      left_version: number
      right_version: number
    }
    const staleDecision = await write(staff, `/match-candidates/${candidateId}/decisions`, {
      decision: 'accepted',
      left_version: detail.left_version + 1,
      right_version: detail.right_version,
      algorithm_version: detail.candidate.algorithm_version,
      master_id: detail.candidate.left_id,
      reason: '旧版决定必须被拒绝，不能改变候选状态。',
    })
    expect(staleDecision.status()).toBe(409)
    expect(sql(`SELECT decision FROM scholar.match_candidate WHERE id='${candidateId}';`)).toBe(
      'pending',
    )
    const outsider = await browser.newContext({ baseURL: origin, ignoreHTTPSErrors: true })
    try {
      const denied = await outsider.request.get(`${origin}/api/v1/match-candidates/${candidateId}`)
      expect(denied.status()).toBe(401)
      const rejected = await write(outsider, `/match-candidates/${candidateId}/decisions`, {
        decision: 'accepted',
        left_version: detail.left_version,
        right_version: detail.right_version,
        algorithm_version: detail.candidate.algorithm_version,
        master_id: detail.candidate.left_id,
        reason: '未登录不得合并',
      })
      expect(rejected.status()).toBe(401)
    } finally {
      await outsider.close()
    }
    await page.goto('/admin/matches')
    await page
      .getByRole('row')
      .filter({ hasText: candidateId })
      .getByRole('button', { name: '查看详情' })
      .click()
    await expect(page.getByRole('table', { name: '两端原件比对' })).toBeVisible()
    await page
      .getByLabel('核实理由')
      .fill('两端 DOI 规范化后一致，题名和作者相同，人工核对两份获准原件。')
    await page.getByLabel(/保留左侧/).check()
    await page.getByRole('button', { name: '合并对象' }).click()
    await page.getByRole('button', { name: '取消' }).click()
    expect(sql(`SELECT decision FROM scholar.match_candidate WHERE id='${candidateId}';`)).toBe(
      'pending',
    )
    await page.getByRole('button', { name: '合并对象' }).click()
    await page.getByRole('button', { name: '确认合并' }).click()
    await expect(page.getByRole('status').filter({ hasText: '已合并' })).toBeVisible()
    const achievementId = sql(
      `SELECT master_id FROM scholar.merge_event WHERE candidate_id='${candidateId}' AND rollback_log_id IS NULL;`,
    )
    expect(achievementId).toMatch(/^[0-9a-f-]{36}$/)
    expect(
      Number(
        sql(
          `SELECT count(DISTINCT r.source_id) FROM scholar.update_source us JOIN scholar.update_record u ON u.id=us.update_id JOIN scholar.source_record r ON r.id=us.record_id WHERE u.entity_type='achievement' AND u.entity_id='${achievementId}' AND r.source_id IN ('${sourceIds[0]}','${sourceIds[1]}');`,
        ),
      ),
    ).toBe(2)
    await page.goto('/admin/review')
    await page.getByLabel('题名或成果编号').fill(achievementId)
    await page.getByRole('button', { name: '应用筛选' }).click()
    await page.getByRole('button', { name: `核对${title}` }).click()
    await page.getByLabel('审核理由').fill('已核实两处来源与同一 DOI，允许审核通过。')
    await page.getByRole('button', { name: '审核通过', exact: true }).click()
    await page.getByRole('button', { name: '确认审核通过' }).click()
    await expect(page.getByRole('status').filter({ hasText: '已完成' })).toBeVisible()
    await page.getByRole('button', { name: `核对${title}` }).click()
    await page.getByLabel('审核理由').fill('公开范围与来源许可已复核。')
    await page.getByRole('button', { name: '公开成果', exact: true }).click()
    await page.getByRole('button', { name: '确认公开成果' }).click()
    await expect(page.getByRole('status').filter({ hasText: '现已公开' })).toBeVisible()
    expect(
      sql(
        `SELECT count(*) FROM scholar.achievement WHERE id='${achievementId}' AND visibility='public' AND review_status='reviewed';`,
      ),
    ).toBe('1')
    expect(
      sql(
        `SELECT count(*) FROM scholar.merge_event m JOIN scholar.match_candidate c ON c.id=m.candidate_id WHERE c.id='${candidateId}' AND m.rollback_log_id IS NULL;`,
      ),
    ).toBe('1')
    await expect
      .poll(() =>
        sql(
          `SELECT count(*) FROM scholar.index_task WHERE state IN ('pending','running','failed');`,
        ),
      )
      .toBe('0')
    const refresh = await fetch('http://127.0.0.1:29201/sf-achievement/_refresh', {
      method: 'POST',
    })
    expect(refresh.ok).toBeTruthy()
    await page.goto(`/?q=${encodeURIComponent(title)}`)
    await expect(page.getByRole('link', { name: title })).toBeVisible({ timeout: 15_000 })
    await page.getByRole('link', { name: title }).click()
    await expect(page.getByRole('heading', { name: title })).toBeVisible()
    const sources = page.getByRole('heading', { name: '来源记录' }).locator('..')
    await expect(sources).toContainText(names[0]!)
    await expect(sources).toContainText(names[1]!)
    const version = sql(
      `SELECT record_version FROM scholar.achievement WHERE id='${achievementId}';`,
    )
    await page.goto('/admin/tasks')
    await page.getByRole('button', { name: '新建任务' }).click()
    await page.getByLabel('任务名称').fill(`issue101-${marker}-repeat`)
    for (let next = 2; next <= 20; next++) {
      if (await page.getByLabel('获准来源').locator(`option[value="${sourceIds[0]}"]`).count())
        break
      await page.getByRole('button', { name: '下一页' }).click()
      await expect(page.getByRole('navigation', { name: '分页' })).toContainText(`第 ${next} 页`)
    }
    await page.getByLabel('获准来源').selectOption(sourceIds[0]!)
    await page.getByLabel('读取模式').selectOption('file')
    await page.getByLabel('文件编号').fill(importIds[0]!)
    await page.getByRole('button', { name: '创建任务' }).click()
    await expect(page.getByRole('dialog', { name: '任务进度' })).toBeVisible()
    await expect
      .poll(() =>
        sql(`SELECT state FROM scholar.collection_task WHERE name='issue101-${marker}-repeat';`),
      )
      .toBe('success')
    expect(
      sql(
        `SELECT count(*) FROM scholar.processing_entry e JOIN scholar.processing_batch b ON b.id=e.batch_id JOIN scholar.collection_task t ON t.id=b.task_id WHERE t.name='issue101-${marker}-repeat' AND e.result='duplicate';`,
      ),
    ).toBe('1')
    expect(sql(`SELECT record_version FROM scholar.achievement WHERE id='${achievementId}';`)).toBe(
      version,
    )
    const settings = 'http://127.0.0.1:29201/sf-achievement/_settings'
    const block = await fetch(settings, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ 'index.blocks.write': true }),
    })
    expect(block.ok).toBeTruthy()
    try {
      await page.goto('/admin/review')
      await page.getByLabel('题名或成果编号').fill(achievementId)
      await page.getByRole('button', { name: '应用筛选' }).click()
      await page.getByRole('button', { name: `核对${title}` }).click()
      await page.getByLabel('审核理由').fill('索引故障时撤回公开，核对数据库立即停止展示。')
      await page.getByRole('button', { name: '撤回公开', exact: true }).click()
      await page.getByRole('button', { name: '确认撤回公开' }).click()
      await expect(page.getByRole('status').filter({ hasText: '当前为私有' })).toBeVisible()
      await expect
        .poll(() =>
          sql(
            `SELECT count(*) FROM scholar.index_task i JOIN scholar.update_record u ON u.id=i.update_id WHERE u.entity_id='${achievementId}' AND i.state='failed';`,
          ),
        )
        .toBe('1')
      await page.goto(`/?q=${encodeURIComponent(title)}`)
      await expect(page.getByRole('heading', { name: /共找到 0 项成果/ })).toBeVisible()
    } finally {
      const unblock = await fetch(settings, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ 'index.blocks.write': false }),
      })
      expect(unblock.ok).toBeTruthy()
    }
    const failedUpdateId = sql(
      `SELECT i.update_id FROM scholar.index_task i JOIN scholar.update_record u ON u.id=i.update_id WHERE u.entity_id='${achievementId}' AND i.state='failed' LIMIT 1;`,
    )
    expect(failedUpdateId).toMatch(/^[0-9a-f-]{36}$/)
    sql(
      `UPDATE scholar.index_task SET ready_at=now() WHERE update_id IN (SELECT id FROM scholar.update_record WHERE entity_id='${achievementId}') AND state='failed';`,
    )
    await expect
      .poll(() => sql(`SELECT state FROM scholar.index_task WHERE update_id='${failedUpdateId}';`))
      .toBe('done')
    expect(
      sql(
        `SELECT count(*) FROM scholar.achievement WHERE id='${achievementId}' AND visibility='private';`,
      ),
    ).toBe('1')
    const mergeId = sql(`SELECT id FROM scholar.merge_event WHERE candidate_id='${candidateId}';`)
    const undo = await write(staff, `/merges/${mergeId}/reversals`, {
      expected_version: Number(
        sql(`SELECT record_version FROM scholar.achievement WHERE id='${achievementId}';`),
      ),
      reason: '已有审核和公开状态修订，不能直接恢复合并前快照。',
    })
    expect(undo.status()).toBe(409)
    expect(
      sql(`SELECT rollback_log_id IS NULL FROM scholar.merge_event WHERE id='${mergeId}';`),
    ).toBe('t')
    const oldUpdateId = sql(
      `SELECT i.update_id FROM scholar.index_task i JOIN scholar.update_record u ON u.id=i.update_id WHERE u.entity_id='${achievementId}' AND i.action='upsert' AND i.state='done' LIMIT 1;`,
    )
    expect(oldUpdateId).toMatch(/^[0-9a-f-]{36}$/)
    sql(
      `UPDATE scholar.index_task SET state='pending',ready_at=now() WHERE update_id='${oldUpdateId}';`,
    )
    await expect
      .poll(() => sql(`SELECT state FROM scholar.index_task WHERE update_id='${oldUpdateId}';`))
      .toBe('obsolete')
    expect(sql(`SELECT visibility FROM scholar.achievement WHERE id='${achievementId}';`)).toBe(
      'private',
    )
  } finally {
    await staff.close()
  }
})
