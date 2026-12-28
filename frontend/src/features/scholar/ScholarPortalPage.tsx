import { useEffect, useState } from 'react'
import { Link, useParams, useSearchParams } from 'react-router'
import { ApiError } from '@/api/client'
import type { components } from '@/api/generated/schema'
import { createAppClient } from '@/app/api'
import { ErrorState, LoadingState } from '@/components/ui'
import { PublicLayout } from '@/layouts/PublicLayout'
import {
  portalAction,
  tabs,
  uuid,
  type Claim,
  type Portal,
  type PortalWorks,
  type WorkType,
} from './portal'

type PortalSession = {
  api: ReturnType<typeof createAppClient>
  account: components['schemas']['Account'] | null
  checking: boolean
  error: string | null
  retry: () => void
}

const pageSize = 20

function message(error: unknown) {
  return error instanceof ApiError
    ? `${error.message} 请求编号 ${error.requestId}`
    : '暂时无法读取资料。'
}

async function viewer(
  identityApi: PortalSession['api'],
  portalId: string,
  account: components['schemas']['Account'],
  signal: AbortSignal,
) {
  try {
    let claim: Claim | undefined
    let page = 1
    for (;;) {
      const { data } = await identityApi.get('/claims', {
        query: { applicant_only: true, page, page_size: 100 },
        signal,
      })
      if (data.items.some((item) => item.applicant_id !== account.account_id))
        throw new Error('申请人与当前账号不符')
      const active = data.items.find(
        (item) =>
          item.portal_id === portalId &&
          ['draft', 'submitted', 'verifying', 'reviewing'].includes(item.state),
      )
      if (active) claim = active
      if (active || !data.has_next) break
      page++
    }
    let owner = false
    if (account.managed_portal_id === portalId) {
      try {
        await identityApi.get('/portals/{portal_id}/settings', {
          path: { portal_id: portalId },
          signal,
        })
        owner = true
      } catch (error) {
        if (!(error instanceof ApiError && (error.status === 403 || error.status === 404)))
          throw error
      }
    }
    return { claim, owner, uncertain: false }
  } catch {
    return { claim: undefined, owner: false, uncertain: true }
  }
}

export function ScholarPortalPage({ session }: { session: PortalSession }) {
  const [api] = useState(() => createAppClient())
  const { api: identityApi, account, checking, error } = session
  const { portalId } = useParams()
  const [params, setParams] = useSearchParams()
  const type = tabs.find((tab) => tab.key === params.get('type'))?.key ?? 'all'
  const requestedPage = Number(params.get('page'))
  const page = Number.isSafeInteger(requestedPage) && requestedPage > 0 ? requestedPage : 1
  const [revision, setRevision] = useState(0)
  const portalKey = `${portalId}:${revision}`
  // 公开资料可在回焦时直接刷新，私人申请只在会话核实完成后读取。
  const [identityRevision, setIdentityRevision] = useState(0)
  const identityKey = `${portalId}:${identityRevision}`
  const worksKey = `${portalKey}:${type}:${page}`
  const [portalResult, setPortalResult] = useState<{ key: string; data?: Portal; error?: string }>()
  const [worksResult, setWorksResult] = useState<{
    key: string
    data?: PortalWorks
    error?: string
  }>()
  const [identityResult, setIdentityResult] = useState<{
    key: string
    claim: Claim | undefined
    owner: boolean
    uncertain: boolean
  }>()
  const portal = portalResult?.key === portalKey ? portalResult.data : undefined
  const portalError = portalResult?.key === portalKey ? portalResult.error : undefined
  const works = worksResult?.key === worksKey ? worksResult.data : undefined
  const worksError = worksResult?.key === worksKey ? worksResult.error : undefined
  const identity = checking
    ? undefined
    : !account
      ? { claim: undefined, owner: false, uncertain: !!error }
      : identityResult?.key === identityKey
        ? identityResult
        : undefined

  useEffect(() => {
    const refresh = () => {
      if (!document.hidden) setRevision((value) => value + 1)
    }
    const restore = (event: PageTransitionEvent) => {
      if (event.persisted) refresh()
    }
    window.addEventListener('focus', refresh)
    window.addEventListener('pageshow', restore)
    document.addEventListener('visibilitychange', refresh)
    return () => {
      window.removeEventListener('focus', refresh)
      window.removeEventListener('pageshow', restore)
      document.removeEventListener('visibilitychange', refresh)
    }
  }, [])

  useEffect(() => {
    if (!portalId || !uuid.test(portalId)) return
    const controller = new AbortController()
    void api
      .get('/portals/{portal_id}', { path: { portal_id: portalId }, signal: controller.signal })
      .then(({ data }) => {
        if (!controller.signal.aborted) setPortalResult({ key: portalKey, data })
      })
      .catch((error: unknown) => {
        if (!controller.signal.aborted) setPortalResult({ key: portalKey, error: message(error) })
      })
    return () => controller.abort()
  }, [api, portalId, portalKey])

  useEffect(() => {
    if (!portalId || !uuid.test(portalId) || !account || checking) return
    const controller = new AbortController()
    void viewer(identityApi, portalId, account, controller.signal).then((result) => {
      if (!controller.signal.aborted) setIdentityResult({ key: identityKey, ...result })
    })
    return () => controller.abort()
  }, [identityApi, portalId, identityKey, account, checking])

  useEffect(() => {
    if (!portalId || !uuid.test(portalId)) return
    const controller = new AbortController()
    void api
      .get('/portals/{portal_id}/achievements', {
        path: { portal_id: portalId },
        query: { ...(type === 'all' ? {} : { type: [type] }), page, page_size: pageSize },
        signal: controller.signal,
      })
      .then(({ data }) => {
        if (!controller.signal.aborted) setWorksResult({ key: worksKey, data })
      })
      .catch((error: unknown) => {
        if (!controller.signal.aborted) setWorksResult({ key: worksKey, error: message(error) })
      })
    return () => controller.abort()
  }, [api, portalId, type, page, worksKey])

  function navigate(nextType: 'all' | WorkType, nextPage: number) {
    setParams(
      nextType === 'all' ? { page: String(nextPage) } : { type: nextType, page: String(nextPage) },
    )
  }

  const action =
    portal && identity && !identity.uncertain
      ? portalAction(portal, identity.claim, identity.owner)
      : undefined
  return (
    <PublicLayout>
      <main className="shell py-8">
        {!portalId || !uuid.test(portalId) ? (
          <ErrorState message="门户编号无效。" />
        ) : portalError ? (
          <ErrorState message={portalError} onRetry={() => setRevision((value) => value + 1)} />
        ) : !portal ? (
          <LoadingState label="正在读取学者门户" />
        ) : (
          <>
            <header className="rounded-xl border border-line bg-white p-8">
              <div className="flex items-start justify-between gap-6">
                <div>
                  <p className="text-sm text-muted">学者门户</p>
                  <h1 className="mt-1 text-3xl font-bold text-ink">{portal.scholar.name}</h1>
                  <p className="mt-3 text-muted">
                    {portal.scholar.institutions.map((item) => item.name).join(' · ') ||
                      '机构未提供'}
                  </p>
                  <p className="mt-1 text-muted">
                    研究方向：
                    {portal.research_area_display_status === 'protected'
                      ? '受保护'
                      : portal.scholar.research_area || '未提供'}
                  </p>
                </div>
                <div className="text-right">
                  <p className="font-semibold text-primary">
                    {identity?.uncertain
                      ? '身份状态待核实'
                      : !identity
                        ? '正在核实身份'
                        : action?.status}
                  </p>
                  {action && (
                    <Link
                      className="mt-3 inline-block rounded-lg bg-ink px-4 py-2 font-semibold text-white"
                      to={action.to}
                    >
                      {action.label}
                    </Link>
                  )}
                  {identity?.uncertain && (
                    <button
                      className="mt-3 block text-primary underline"
                      onClick={
                        error ? session.retry : () => setIdentityRevision((value) => value + 1)
                      }
                    >
                      重试身份核实
                    </button>
                  )}
                </div>
              </div>
              {portal.display_text && (
                <p className="mt-5 whitespace-pre-wrap border-t border-line pt-5">
                  {portal.display_text}
                </p>
              )}
              <p className="mt-5 text-sm text-muted">
                公开成果 {portal.visible_count} 项 · 更新于{' '}
                {new Date(portal.updated_at).toLocaleDateString('zh-CN')}
              </p>
            </header>
            <div className="mt-6 grid grid-cols-[minmax(0,1fr)_300px] gap-6">
              <section className="rounded-xl border border-line bg-white p-6">
                <nav aria-label="成果分类" className="flex gap-6 border-b border-line">
                  {tabs.map((tab) => (
                    <button
                      key={tab.key}
                      aria-current={type === tab.key ? 'page' : undefined}
                      className="border-b-2 border-transparent pb-3 aria-[current=page]:border-primary aria-[current=page]:font-semibold aria-[current=page]:text-primary"
                      onClick={() => navigate(tab.key, 1)}
                    >
                      {tab.label}
                    </button>
                  ))}
                </nav>
                {worksError ? (
                  <ErrorState
                    message={worksError}
                    onRetry={() => setRevision((value) => value + 1)}
                  />
                ) : !works ? (
                  <LoadingState label="正在读取公开成果" />
                ) : (
                  <>
                    <p className="my-4 text-sm text-muted">共 {works.total} 项</p>
                    {works.items.length === 0 ? (
                      <p className="py-12 text-center text-muted">暂无公开成果</p>
                    ) : (
                      <ul className="divide-y divide-line">
                        {works.items.map((work) => (
                          <li key={work.achievement_id} className="py-5">
                            <h2 className="text-lg font-semibold text-ink">{work.title}</h2>
                            <p className="mt-1 text-sm text-muted">
                              {work.year ?? '年份未提供'} ·{' '}
                              {work.institutions.map((item) => item.name).join('、') ||
                                '机构未提供'}
                            </p>
                            <p className="mt-2 text-sm">
                              {work.authors.map((author, index) => (
                                <span key={`${author.position_no}-${index}`}>
                                  {index > 0 && '、'}
                                  {author.portal_id ? (
                                    <Link
                                      className="text-primary hover:underline"
                                      to={`/scholars/${author.portal_id}`}
                                    >
                                      {author.raw_name}
                                    </Link>
                                  ) : (
                                    author.raw_name
                                  )}
                                </span>
                              ))}
                            </p>
                          </li>
                        ))}
                      </ul>
                    )}
                    <div className="mt-5 flex items-center justify-center gap-6">
                      <button disabled={page <= 1} onClick={() => navigate(type, page - 1)}>
                        上一页
                      </button>
                      <span>第 {page} 页</span>
                      <button disabled={!works.has_next} onClick={() => navigate(type, page + 1)}>
                        下一页
                      </button>
                    </div>
                  </>
                )}
              </section>
              <aside className="self-start rounded-xl border border-line bg-white p-6">
                <h2 className="text-lg font-semibold text-ink">公开资料</h2>
                <dl className="mt-4 space-y-4">
                  <div>
                    <dt className="text-muted">ORCID</dt>
                    <dd>
                      {portal.orcid_display_status === 'protected'
                        ? '受保护'
                        : portal.scholar.orcid || '未提供'}
                    </dd>
                  </div>
                  <div>
                    <dt className="text-muted">研究方向</dt>
                    <dd>
                      {portal.research_area_display_status === 'protected'
                        ? '受保护'
                        : portal.scholar.research_area || '未提供'}
                    </dd>
                  </div>
                </dl>
                <Link
                  className="mt-6 inline-block text-primary hover:underline"
                  to={`/corrections?target_type=portal&target_id=${portal.portal_id}&expected_version=${portal.version}`}
                >
                  报告资料问题
                </Link>
              </aside>
            </div>
          </>
        )}
      </main>
    </PublicLayout>
  )
}
