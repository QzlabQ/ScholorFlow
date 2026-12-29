import { correctionLink } from '@/features/notification'
import { useEffect, useState, type ReactNode } from 'react'
import { Link, useLocation, useNavigate, useParams } from 'react-router'
import type { components } from '@/api/generated/schema'
import { ApiError } from '@/api/client'
import { createAppClient } from '@/app/api'
import { ErrorState, LoadingState } from '@/components/ui/Feedback'
import { PublicLayout } from '@/layouts/PublicLayout'

type WorkDetail = components['schemas']['WorkDetail']
type ScholarDetail = components['schemas']['ScholarDetail']
type InstitutionDetail = components['schemas']['InstitutionDetail']
type PublicSource = components['schemas']['PublicSource']
type Kind = 'achievement' | 'scholar' | 'institution'

const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i

function date(value?: string) {
  if (!value) return '未提供'
  const parsed = new Date(value)
  return Number.isNaN(parsed.valueOf())
    ? '未提供'
    : new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' }).format(parsed)
}

function sourceLabel(source: PublicSource) {
  return source.license_note || '许可说明未公开或未提供'
}

function safeSourceUrl(value: string) {
  try {
    const url = new URL(value)
    return url.protocol === 'https:' || url.protocol === 'http:' ? url.href : undefined
  } catch {
    return undefined
  }
}

function issueMessage(error: unknown) {
  if (error instanceof ApiError) {
    if (error.status === 404) return '该资料不存在、已隐藏或已撤回。当前页面不显示受限内容。'
    return `${error.message}（请求编号 ${error.requestId}）`
  }
  return '详情暂时不可用，请稍后重试。'
}

export function PublicDetailPage({ kind }: { kind: Kind }) {
  const { id = '' } = useParams()
  const location = useLocation()
  const navigate = useNavigate()
  const [api] = useState(() => createAppClient())
  const [response, setResponse] = useState<{
    key: string
    detail?: WorkDetail | ScholarDetail | InstitutionDetail
    error?: string
  }>()
  const [retryNumber, setRetryNumber] = useState(0)
  const isIdValid = uuid.test(id)
  const search = location.search
  const requestKey = `${kind}/${id}/${retryNumber}`
  const currentResponse = response?.key === requestKey ? response : undefined
  const loading = isIdValid && !currentResponse
  const error = !isIdValid ? '资料编号无效。' : (currentResponse?.error ?? '')
  const detail = currentResponse?.detail
  const routeState =
    location.state && typeof location.state === 'object'
      ? (location.state as Record<string, unknown>)
      : {}
  const requestedReturnTo = routeState.returnTo
  const back =
    typeof requestedReturnTo === 'string' && /^\/(?!\/)/.test(requestedReturnTo)
      ? requestedReturnTo
      : search
        ? `/${search}`
        : '/'
  const returnState = {
    returnTo: back,
    scrollY: typeof routeState.scrollY === 'number' ? routeState.scrollY : 0,
  }

  useEffect(() => {
    if (!isIdValid) return
    const controller = new AbortController()
    const request =
      kind === 'achievement'
        ? api.get('/achievements/{achievement_id}', {
            path: { achievement_id: id },
            signal: controller.signal,
          })
        : kind === 'scholar'
          ? api.get('/scholars/{scholar_id}', {
              path: { scholar_id: id },
              signal: controller.signal,
            })
          : api.get('/institutions/{institution_id}', {
              path: { institution_id: id },
              signal: controller.signal,
            })
    void request
      .then(({ data }) => setResponse({ key: requestKey, detail: data }))
      .catch((requestError: unknown) => {
        if (requestError instanceof DOMException && requestError.name === 'AbortError') return
        setResponse({ key: requestKey, error: issueMessage(requestError) })
      })
    return () => controller.abort()
  }, [api, id, isIdValid, kind, requestKey])

  return (
    <PublicLayout>
      <main className="shell py-8">
        <nav aria-label="面包屑" className="mb-6 text-sm text-muted">
          <Link
            className="text-primary hover:underline"
            state={{ restoreScrollY: returnState.scrollY }}
            to={back}
          >
            成果检索
          </Link>
          <span aria-hidden="true"> / </span>
          <span>
            {kind === 'achievement' ? '成果详情' : kind === 'scholar' ? '学者详情' : '机构详情'}
          </span>
        </nav>
        {loading && <LoadingState label="正在读取公开资料" />}
        {error && (
          <ErrorState
            message={error}
            onRetry={() => {
              if (error.includes('不存在') || error.includes('无效')) {
                navigate(back, { state: { restoreScrollY: returnState.scrollY } })
              } else {
                setRetryNumber((value) => value + 1)
              }
            }}
            retryLabel={error.includes('不存在') || error.includes('无效') ? '返回检索' : '重试'}
          />
        )}
        {!loading &&
          !error &&
          detail &&
          (kind === 'achievement' && 'work' in detail ? (
            <WorkView detail={detail} search={search} returnState={returnState} />
          ) : kind === 'scholar' && 'scholar' in detail ? (
            <ScholarView detail={detail} search={search} returnState={returnState} />
          ) : kind === 'institution' && 'institution' in detail ? (
            <InstitutionView detail={detail} search={search} returnState={returnState} />
          ) : null)}
      </main>
    </PublicLayout>
  )
}

function WorkView({
  detail,
  search,
  returnState,
}: {
  detail: WorkDetail
  search: string
  returnState: { returnTo: string; scrollY: number }
}) {
  const work = detail.work
  const authors = [...work.authors].sort(
    (left, right) =>
      (left.position_no ?? Number.MAX_SAFE_INTEGER) -
      (right.position_no ?? Number.MAX_SAFE_INTEGER),
  )
  const type = {
    paper: '论文',
    patent: '专利',
    project: '项目',
    award: '奖励',
  }[work.type]
  const institutions = work.institutions

  return (
    <div className="detail-grid">
      <article className="detail-main">
        <div className="mb-3 flex flex-wrap items-center gap-2">
          <span className="detail-badge">{type}</span>
          <span className="detail-badge detail-badge-success">已公开</span>
        </div>
        <h1 className="detail-title">{work.title}</h1>
        <p className="mt-3 text-muted">
          {work.year ?? '年份未提供'} · 正式记录第 {work.record_version} 版
        </p>
        <section className="detail-section">
          <h2>署名与机构</h2>
          {authors.length ? (
            <ol className="grid gap-2">
              {authors.map((author, index) => (
                <li
                  className="flex flex-wrap items-baseline gap-x-2"
                  key={`${author.raw_name}:${index}`}
                >
                  <span className="text-muted">{author.position_no ?? index + 1}.</span>
                  {author.scholar_id ? (
                    <Link
                      className="text-primary hover:underline"
                      state={returnState}
                      to={`/scholar-records/${author.scholar_id}${search}`}
                    >
                      {author.raw_name}
                    </Link>
                  ) : (
                    <span>{author.raw_name}</span>
                  )}
                  {author.roles.length > 0 && (
                    <span className="text-xs text-muted">{author.roles.join('、')}</span>
                  )}
                  {author.institutions.map((institution) => (
                    <Link
                      className="text-sm text-muted hover:text-primary hover:underline"
                      key={institution.id}
                      state={returnState}
                      to={`/institutions/${institution.id}${search}`}
                    >
                      {institution.name}
                    </Link>
                  ))}
                </li>
              ))}
            </ol>
          ) : (
            <p className="text-muted">署名信息未提供。</p>
          )}
          {institutions.length > 0 && (
            <p className="mt-3 text-sm text-muted">
              关联机构：
              {institutions.map((institution, index) => (
                <span key={institution.id}>
                  {index > 0 && '、'}
                  <Link
                    className="text-primary hover:underline"
                    state={returnState}
                    to={`/institutions/${institution.id}${search}`}
                  >
                    {institution.name}
                  </Link>
                </span>
              ))}
            </p>
          )}
          {authors.some((author) => author.scholar_id) && (
            <div className="mt-3 flex flex-wrap gap-x-4 gap-y-2 text-sm">
              {authors
                .filter((author) => author.scholar_id)
                .map((author, index) => (
                  <Link
                    className="text-primary hover:underline"
                    key={`${author.scholar_id}:${index}`}
                    state={returnState}
                    to={`/?entity_type=achievement&author_id=${author.scholar_id}`}
                  >
                    检索{author.raw_name}的公开成果
                  </Link>
                ))}
            </div>
          )}
        </section>
        {work.abstract && (
          <section className="detail-section">
            <h2>摘要</h2>
            <p className="detail-prose">{work.abstract}</p>
          </section>
        )}
        <section className="detail-section">
          <h2>著录信息</h2>
          <dl className="detail-list">
            <dt>标识</dt>
            <dd>{work.identifiers.length ? work.identifiers.join('、') : '未提供'}</dd>
            <dt>领域</dt>
            <dd>
              {work.domains.length ? work.domains.map((item) => item.name).join('、') : '未提供'}
            </dd>
            <dt>关键词</dt>
            <dd>{work.keywords?.length ? work.keywords.join('、') : '未提供'}</dd>
            {detail.detail.type === 'paper' && (
              <>
                <dt>载体</dt>
                <dd>{detail.detail.venue ?? '未提供'}</dd>
                <dt>DOI</dt>
                <dd>{detail.detail.doi ?? '未提供'}</dd>
              </>
            )}
            {detail.detail.type === 'patent' && (
              <>
                <dt>国家或地区</dt>
                <dd>{detail.detail.country_code}</dd>
                <dt>申请号</dt>
                <dd>{detail.detail.application_no ?? '未提供'}</dd>
              </>
            )}
            {detail.detail.type === 'project' && (
              <>
                <dt>资助方</dt>
                <dd>{detail.detail.funder}</dd>
                <dt>批准号</dt>
                <dd>{detail.detail.approval_no ?? '未提供'}</dd>
              </>
            )}
            {detail.detail.type === 'award' && (
              <>
                <dt>授予单位</dt>
                <dd>{detail.detail.issuer}</dd>
                <dt>等级</dt>
                <dd>{detail.detail.grade ?? '未提供'}</dd>
              </>
            )}
          </dl>
          {detail.citation && (
            <blockquote className="mt-4 border-l-2 border-primary pl-4 text-muted">
              {detail.citation}
            </blockquote>
          )}
        </section>
      </article>
      <aside className="detail-side">
        <InfoSection title="公开状态">
          <p>已审核并公开</p>
          <p className="text-sm text-muted">最近更新 {date(work.updated_at)}</p>
        </InfoSection>
        <Sources sources={work.sources} />
      </aside>
    </div>
  )
}

function ScholarView({
  detail,
  search,
  returnState,
}: {
  detail: ScholarDetail
  search: string
  returnState: { returnTo: string; scrollY: number }
}) {
  const scholar = detail.scholar
  return (
    <div className="detail-grid">
      <article className="detail-main">
        <div className="mb-3 flex flex-wrap gap-2">
          <span className="detail-badge">学者</span>
          <span className="detail-badge detail-badge-success">已核实</span>
        </div>
        <h1 className="detail-title">{scholar.name}</h1>
        {scholar.portal_id && (
          <Link
            className="mt-3 inline-block text-primary hover:underline"
            to={`/scholars/${scholar.portal_id}`}
          >
            查看个人门户
          </Link>
        )}
        <section className="detail-section">
          <h2>公开资料</h2>
          <dl className="detail-list">
            <dt>机构</dt>
            <dd>
              {scholar.institutions.length
                ? scholar.institutions.map((item, index) => (
                    <span key={item.id}>
                      {index > 0 && '、'}
                      <Link
                        className="text-primary hover:underline"
                        state={returnState}
                        to={`/institutions/${item.id}${search}`}
                      >
                        {item.name}
                      </Link>
                    </span>
                  ))
                : '未公开或未提供'}
            </dd>
            <dt>研究方向</dt>
            <dd>{scholar.research_area || '未公开或未提供'}</dd>
            <dt>ORCID</dt>
            <dd>{scholar.orcid || '未公开或未提供'}</dd>
            <dt>资料版本</dt>
            <dd>第 {scholar.record_version} 版</dd>
            <dt>最近更新</dt>
            <dd>{date(scholar.updated_at)}</dd>
          </dl>
        </section>
        <section className="detail-section">
          <h2>相关检索</h2>
          <Link
            className="text-primary hover:underline"
            to={`/?entity_type=achievement&author_id=${scholar.scholar_id}`}
          >
            检索该学者的公开成果
          </Link>
        </section>
      </article>
      <aside className="detail-side">
        <InfoSection title="核验状态">
          <p>已审核并公开</p>
          <p className="text-sm text-muted">身份相关的受保护信息不会在此展示。</p>
        </InfoSection>
        <Sources sources={scholar.sources} />
      </aside>
    </div>
  )
}

function InstitutionView({
  detail,
  search,
  returnState,
}: {
  detail: InstitutionDetail
  search: string
  returnState: { returnTo: string; scrollY: number }
}) {
  const institution = detail.institution
  return (
    <div className="detail-grid">
      <article className="detail-main">
        <div className="mb-3 flex flex-wrap gap-2">
          <span className="detail-badge">机构</span>
          <span className="detail-badge detail-badge-success">已核实</span>
        </div>
        <h1 className="detail-title">{institution.name}</h1>
        <Link
          className="text-primary hover:underline"
          to={correctionLink({
            target_type: 'institution',
            target_id: institution.institution_id,
            expected_version: institution.record_version,
          })}
        >
          机构资料纠错
        </Link>
        <section className="detail-section">
          <h2>公开资料</h2>
          <dl className="detail-list">
            <dt>别名</dt>
            <dd>{institution.aliases.length ? institution.aliases.join('、') : '未提供'}</dd>
            <dt>统一标识</dt>
            <dd>{institution.authority_key || '未公开或未提供'}</dd>
            <dt>资料版本</dt>
            <dd>第 {institution.record_version} 版</dd>
            <dt>最近更新</dt>
            <dd>{date(institution.updated_at)}</dd>
            {institution.parent_id && (
              <>
                <dt>上级机构</dt>
                <dd>
                  <Link
                    className="text-primary hover:underline"
                    state={returnState}
                    to={`/institutions/${institution.parent_id}${search}`}
                  >
                    查看上级机构
                  </Link>
                </dd>
              </>
            )}
          </dl>
        </section>
        <section className="detail-section">
          <h2>相关检索</h2>
          <Link
            className="text-primary hover:underline"
            to={`/?entity_type=achievement&institution_id=${institution.institution_id}`}
          >
            检索该机构的公开成果
          </Link>
        </section>
      </article>
      <aside className="detail-side">
        <InfoSection title="核验状态">
          <p>已审核并公开</p>
          <p className="text-sm text-muted">仅展示允许公开的机构资料。</p>
        </InfoSection>
        <Sources sources={institution.sources} />
      </aside>
    </div>
  )
}

function InfoSection({ title, children }: { title: string; children: ReactNode }) {
  return (
    <section className="detail-card">
      <h2>{title}</h2>
      <div className="mt-3 grid gap-2">{children}</div>
    </section>
  )
}

function Sources({ sources }: { sources: PublicSource[] }) {
  return (
    <section className="detail-card">
      <h2>来源记录</h2>
      {sources.length ? (
        <ol className="mt-3 grid gap-4">
          {sources.map((source, index) => (
            <li className="border-t border-line pt-3" key={`${source.source_url}:${index}`}>
              {safeSourceUrl(source.source_url) ? (
                <a
                  className="font-semibold text-primary hover:underline"
                  href={safeSourceUrl(source.source_url)}
                  rel="noopener noreferrer"
                  target="_blank"
                >
                  {source.source_name}
                </a>
              ) : (
                <span className="font-semibold">{source.source_name}</span>
              )}
              <dl className="mt-2 grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-xs text-muted">
                {source.published_on && (
                  <>
                    <dt>公布日期</dt>
                    <dd>{source.published_on}</dd>
                  </>
                )}
                <dt>采集时间</dt>
                <dd>{date(source.collected_at)}</dd>
                {source.verified_at && (
                  <>
                    <dt>最近核实</dt>
                    <dd>{date(source.verified_at)}</dd>
                  </>
                )}
                <dt>许可说明</dt>
                <dd>{sourceLabel(source)}</dd>
              </dl>
            </li>
          ))}
        </ol>
      ) : (
        <p className="mt-3 text-sm text-muted">来源记录暂未提供。</p>
      )}
    </section>
  )
}
