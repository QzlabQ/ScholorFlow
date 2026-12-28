import { expect, test } from '@playwright/test'

const accountId = '00000000-0000-4000-8000-000000000011'
const portalId = '00000000-0000-4000-8000-000000000003'
const applicationId = '00000000-0000-4000-8000-000000000006'
const scholarId = '00000000-0000-4000-8000-000000000012'
const at = '2026-11-15T09:30:00+08:00'

test('申请人暂存、刷新恢复并正式提交，受理进度来自详情接口', async ({ page, baseURL }) => {
  let draftVersion = 0
  let version = 1
  let state = 'draft'
  let statement = ''
  let orcid = ''
  let writes = 0
  let saveBody: Record<string, unknown> | null = null
  let submitBody: Record<string, unknown> | null = null
  const account = { account_id: accountId, login_name: 'applicant', roles: ['researcher'] }
  const expiresAt = new Date(Date.now() + 3600000).toISOString()
  const claim = () => ({
    application_id: applicationId,
    portal_id: portalId,
    state,
    version,
    material_version: 1,
    updated_at: at,
    applicant_id: accountId,
    scholar_name: '李青',
    ...(state === 'submitted' ? { submitted_at: at } : {}),
  })

  await page.route('**/api/v1/**', async (route) => {
    const request = route.request()
    const { pathname } = new URL(request.url())
    const id = request.headers()['x-request-id'] ?? ''
    const method = request.method()
    const reply = (data: object, status = 200, location?: string) =>
      route.fulfill({
        status,
        headers: {
          'X-Request-Id': id,
          'X-Schema-Version': '1.0',
          'Cache-Control': 'no-store',
          ...(location ? { Location: location } : {}),
        },
        json: { request_id: id, schema_version: '1.0', ...data },
      })
    if (pathname === '/api/v1/sessions/current') return reply({ account, expires_at: expiresAt })
    if (pathname === '/api/v1/sessions/csrf') return reply({ csrf_token: crypto.randomUUID() })
    if (pathname === `/api/v1/portals/${portalId}`)
      return reply({
        portal_id: portalId,
        claimed: false,
        version: 1,
        visible_count: 0,
        orcid_display_status: 'missing',
        research_area_display_status: 'missing',
        updated_at: at,
        scholar: {
          entity_type: 'scholar',
          scholar_id: scholarId,
          portal_id: portalId,
          name: '李青',
          institutions: [],
          sources: [
            { source_name: '测试来源', source_url: 'https://example.org', collected_at: at },
          ],
          record_version: 1,
          updated_at: at,
          review_status: 'reviewed',
          visibility: 'public',
          quality_flags: [],
        },
      })
    if (pathname === '/api/v1/claims' && method === 'GET')
      return reply({ items: [claim()], total: 1, page: 1, page_size: 100, has_next: false })
    if (pathname === `/api/v1/claims/${applicationId}` && method === 'GET')
      return reply({
        claim: claim(),
        draft_version: draftVersion,
        statement: state === 'submitted' ? statement : '',
        evidence: state === 'submitted' ? { orcid } : {},
        ...(draftVersion ? { draft_statement: statement, draft_evidence: { orcid } } : {}),
        history: [
          { state: 'draft', at },
          ...(state === 'submitted' ? [{ state: 'submitted', at }] : []),
        ],
      })
    if (pathname === `/api/v1/claims/${applicationId}` && method === 'PATCH') {
      const body = request.postDataJSON()
      saveBody = body
      draftVersion = 1
      statement = body.statement
      orcid = body.evidence.orcid
      writes++
      return reply({
        application_id: applicationId,
        portal_id: portalId,
        state,
        version,
        material_version: 1,
        updated_at: at,
        draft_version: draftVersion,
      })
    }
    if (pathname === `/api/v1/claims/${applicationId}/submissions` && method === 'POST') {
      const body = request.postDataJSON()
      submitBody = body
      state = 'submitted'
      version = 2
      draftVersion = 0
      writes++
      return reply(
        {
          application_id: applicationId,
          portal_id: portalId,
          state,
          version,
          material_version: 1,
          updated_at: at,
          draft_version: 0,
        },
        201,
        `/api/v1/claims/${applicationId}/submissions/1`,
      )
    }
    return route.abort()
  })

  await page.goto(
    new URL(
      `/researcher/claims?application_id=${applicationId}`,
      baseURL ?? 'http://127.0.0.1:5173',
    ).href,
  )
  await page.getByLabel('申请说明').fill('本人任职于示例大学。')
  await page.getByLabel('ORCID').fill('0000-0000-0000-000X')
  await page.getByRole('button', { name: '保存草稿' }).click()
  await expect(page.getByText('草稿已保存。')).toBeVisible()
  expect(saveBody).toMatchObject({ expected_version: 1, expected_draft_version: 0 })
  await page.reload()
  await expect(page.getByLabel('申请说明')).toHaveValue('本人任职于示例大学。')
  await page.getByLabel('我确认提交的材料真实，并同意人工核验。').check()
  await page.getByRole('button', { name: '确认并提交申请' }).click()
  await expect(page.getByText(/申请已受理，编号/)).toBeVisible()
  expect(submitBody).toMatchObject({
    expected_version: 1,
    expected_draft_version: 1,
    consent: true,
  })
  await page.reload()
  await expect(page.getByText('已提交', { exact: true }).first()).toBeVisible()
  expect(writes).toBe(2)
})
